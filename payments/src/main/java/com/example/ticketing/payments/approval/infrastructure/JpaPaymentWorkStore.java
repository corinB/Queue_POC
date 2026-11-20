package com.example.ticketing.payments.approval.infrastructure;

import com.example.ticketing.payments.approval.application.PaymentWork;
import com.example.ticketing.payments.approval.application.PaymentWorkStore;
import com.example.ticketing.payments.approval.domain.model.Payment;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

@Repository
@RequiredArgsConstructor
class JpaPaymentWorkStore implements PaymentWorkStore {
    private final EntityManager entityManager;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Override
    @Transactional
    public Acceptance accept(PaymentWork.Request request, Instant now, boolean stopIfAbsent) {
        if (request.kind() == PaymentWork.Kind.APPROVAL) {
            var initial = new Payment(request.orderId(), request.amountInWon(), request.cutoff());
            entityManager.createNativeQuery("""
                    insert into payment_order (order_id, approval_key, snapshot) values (:order, :approval, :snapshot)
                    on conflict (order_id) do nothing
                    """).setParameter("order", request.orderId())
                    .setParameter("approval", UUID.randomUUID().toString())
                    .setParameter("snapshot", mapper.writeValueAsString(initial.snapshot())).executeUpdate();
        }
        PaymentOrderRow order = lockOrder(request.orderId());
        PaymentReceiptRow existing = entityManager.find(PaymentReceiptRow.class, request.key());
        if (existing != null) {
            PaymentWork saved = read(existing);
            if (!saved.request().sameInput(request)) {
                throw new Conflict();
            }
            return new Acceptance(saved, false);
        }

        Payment payment = restore(order);
        PaymentWork work = request.kind() == PaymentWork.Kind.APPROVAL
                ? acceptApproval(request, payment, order.approvalKey, stopIfAbsent) : acceptRefund(request, payment);
        int inserted = entityManager.createNativeQuery("""
                insert into payment_receipt (work_key, order_id, kind, payload, ready_at)
                values (:key, :order, :kind, :payload, case when :stopped then null else cast(:ready as timestamptz) end)
                on conflict (work_key) do nothing
                """).setParameter("key", request.key()).setParameter("order", request.orderId())
                .setParameter("kind", request.kind().name()).setParameter("payload", mapper.writeValueAsString(work))
                .setParameter("stopped", work.status().isFinal())
                .setParameter("ready", now).executeUpdate();
        if (inserted != 1) {
            throw new Conflict();
        }
        order.snapshot = mapper.writeValueAsString(payment.snapshot());
        return new Acceptance(work, true);
    }

    private PaymentWork acceptApproval(PaymentWork.Request request, Payment payment, String approvalKey, boolean stopIfAbsent) {
        Payment.Snapshot saved = payment.snapshot();
        if (saved.amountInWon() != request.amountInWon() || !saved.purchaseDeadline().equals(request.cutoff())
                || (saved.pgPaymentKey() != null && !saved.pgPaymentKey().equals(request.pgPaymentKey()))) {
            throw new Conflict();
        }
        if (stopIfAbsent) {
            return new PaymentWork(request, approvalKey).status(PaymentWork.Status.NOT_SENT);
        }
        if (payment.firstSentAt().isPresent() || payment.status() == Payment.Status.TRANSMISSION_UNKNOWN || hasOpenApproval(request.orderId())) {
            throw new Conflict();
        }
        return new PaymentWork(request, approvalKey);
    }

    private PaymentWork acceptRefund(PaymentWork.Request request, Payment payment) {
        String approvalKey = payment.approvalTransaction().orElseThrow(Conflict::new).approvalKey();
        PaymentWork work = new PaymentWork(request, approvalKey);
        payment.requestFullRefund(work.refund(), request.acceptedAt(), request.cutoff(), true).orElseThrow(Conflict::new);
        return work;
    }

    private boolean hasOpenApproval(String orderId) {
        return !entityManager.createNativeQuery("""
                select work_key from payment_receipt
                where order_id = :order and kind = 'APPROVAL' and ready_at is not null limit 1
                """).setParameter("order", orderId).getResultList().isEmpty();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PaymentWork> find(PaymentWork.Kind kind, String orderId, String id) {
        PaymentReceiptRow row = entityManager.find(PaymentReceiptRow.class, kind.key(id));
        return row == null || !row.orderId.equals(orderId) ? Optional.empty() : Optional.of(read(row));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<List<PaymentWork>> findAll(String orderId) {
        if (entityManager.find(PaymentOrderRow.class, orderId) == null) {
            return Optional.empty();
        }
        return Optional.of(entityManager.createQuery("""
                select receipt from PaymentReceiptRow receipt where receipt.orderId = :order order by receipt.key
                """, PaymentReceiptRow.class).setParameter("order", orderId).getResultList().stream().map(this::read).toList());
    }

    @Override
    @Transactional
    public Optional<Claim> claim(Instant now, Instant leaseUntil) {
        List<?> candidates = entityManager.createNativeQuery("""
                select work_key from payment_receipt where ready_at <= :now
                and (lease_until is null or lease_until <= :now)
                order by ready_at, work_key limit 1 for update skip locked
                """, String.class).setParameter("now", now).getResultList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        PaymentReceiptRow row = entityManager.find(PaymentReceiptRow.class, candidates.getFirst());
        return Optional.of(lease(row, read(row), leaseUntil));
    }

    @Override
    @Transactional
    public Optional<Claim> claimApproval(String orderId, String attemptId, Instant now, Instant leaseUntil) {
        List<?> candidates = entityManager.createNativeQuery("""
                select work_key from payment_receipt where work_key = :key and order_id = :order and kind = 'APPROVAL'
                and ready_at <= :now and (lease_until is null or lease_until <= :now)
                for update skip locked
                """, String.class).setParameter("key", PaymentWork.Kind.APPROVAL.key(attemptId))
                .setParameter("order", orderId).setParameter("now", now).getResultList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        PaymentReceiptRow row = entityManager.find(PaymentReceiptRow.class, candidates.getFirst());
        PaymentWork work = read(row);
        return work.status() == PaymentWork.Status.ACCEPTED ? Optional.of(lease(row, work, leaseUntil)) : Optional.empty();
    }

    private Claim lease(PaymentReceiptRow row, PaymentWork work, Instant leaseUntil) {
        row.leaseToken = UUID.randomUUID().toString();
        row.leaseUntil = leaseUntil;
        return new Claim(work, row.leaseToken);
    }

    @Override
    @Transactional
    public Optional<PaymentWork> change(Claim claim, BiFunction<Payment, PaymentWork, PaymentWork> update) {
        PaymentOrderRow order = lockOrder(claim.work().request().orderId());
        PaymentReceiptRow row = lockReceipt(claim);
        if (row == null || !clock.instant().isBefore(row.leaseUntil)) {
            return Optional.empty();
        }
        Payment payment = restore(order);
        PaymentWork work = update.apply(payment, read(row));
        if (work == null) {
            return Optional.empty();
        }
        order.snapshot = mapper.writeValueAsString(payment.snapshot());
        row.payload = mapper.writeValueAsString(work);
        if (work.status().isFinal()) {
            row.readyAt = null;
        }
        return Optional.of(work);
    }

    @Override
    @Transactional
    public void release(Claim claim, Instant nextCheckAt) {
        PaymentReceiptRow row = lockReceipt(claim);
        if (row != null) {
            row.leaseToken = null;
            row.leaseUntil = null;
            if (row.readyAt != null) {
                row.readyAt = nextCheckAt;
            }
        }
    }

    private PaymentOrderRow lockOrder(String orderId) {
        PaymentOrderRow order = entityManager.find(PaymentOrderRow.class, orderId, LockModeType.PESSIMISTIC_WRITE);
        if (order == null) {
            throw new NotFound();
        }
        return order;
    }

    private PaymentReceiptRow lockReceipt(Claim claim) {
        PaymentReceiptRow row = entityManager.find(PaymentReceiptRow.class, claim.work().request().key(), LockModeType.PESSIMISTIC_WRITE);
        return row != null && claim.token().equals(row.leaseToken) ? row : null;
    }

    private Payment restore(PaymentOrderRow row) {
        return Payment.restore(mapper.readValue(row.snapshot, Payment.Snapshot.class));
    }

    private PaymentWork read(PaymentReceiptRow row) {
        return mapper.readValue(row.payload, PaymentWork.class);
    }
}
