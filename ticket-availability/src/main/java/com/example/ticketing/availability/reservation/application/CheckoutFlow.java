package com.example.ticketing.availability.reservation.application;

import com.example.ticketing.availability.admission.application.AdmissionCheckoutSettlement;
import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.admission.application.AdmittedEntryReader;
import com.example.ticketing.availability.admission.application.AdmittedEntryWithdrawal;
import com.example.ticketing.availability.inventory.application.StockInventory;
import com.example.ticketing.availability.inventory.application.TicketStockSales;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import com.example.ticketing.availability.reservation.application.PurchaseRepository.Purchase;
import com.example.ticketing.availability.reservation.application.PurchaseWork.ApprovalAttempt;
import com.example.ticketing.availability.reservation.application.PurchaseWork.Contact;
import com.example.ticketing.availability.reservation.domain.model.CancellationRequest;
import com.example.ticketing.availability.reservation.domain.model.Reservation;
import com.example.ticketing.availability.reservation.domain.model.Reservation.ApprovalTransmission;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class CheckoutFlow implements AdmittedEntryWithdrawal {
    private static final int RECOVERY_BATCH = 64;
    private static final Duration APPROVAL_CONTACT_LEASE = Duration.ofSeconds(15);

    private final ReservationOrders orders;
    private final PurchaseRepository purchases;
    private final PurchasePayments payments;
    private final StockInventory inventory;
    private final TicketStockSales sales;
    private final AdmittedEntryReader admissions;
    private final AdmissionCheckoutSettlement settlement;
    private final ApplicationEventPublisher events;
    private final CancellationStockRecovery restoration;
    private final Clock clock;
    @Value("${ticketing.admission.mode:legacy}")
    private String admissionMode;
    private int expiryOffset;
    private String recoveryCursor = "";

    public ApprovalAttempt beginPayment(String id, String buyer, String key, String pgPaymentKey) {
        ReservationOrders.requireKey(key);
        if (pgPaymentKey == null || pgPaymentKey.isBlank()) {
            throw PurchaseFailure.invalid("PG 결제 키가 필요합니다");
        }
        orders.owned(id, buyer);
        var start = purchases.update(id, purchase -> {
            ApprovalAttempt attempt = createAttempt(purchase, key, pgPaymentKey);
            ApprovalContact contact = "split".equals(admissionMode) && "READY".equals(attempt.status())
                    ? claimContact(purchase, attempt.attemptId()) : null;
            return new PaymentStart(attempt.attemptId(), contact);
        });
        tryAdvance(id, start.contact());
        return attempt(id, buyer, start.attemptId());
    }

    private ApprovalAttempt createAttempt(Purchase purchase, String key, String pgPaymentKey) {
        ApprovalAttempt saved = purchase.work().attempts().get(key);
        if (saved != null) {
            if (!saved.pgPaymentKey().equals(pgPaymentKey)) {
                throw ReservationOrders.keyConflict();
            }
            return saved;
        }
        Reservation reservation = purchase.reservation();
        if (reservation.status() != Reservation.Status.FULLY_HELD || reservation.purchaseDeadline().hasElapsedAt(clock.instant())
                || transmission(purchase) != ApprovalTransmission.NOT_SENT) {
            throw ReservationOrders.stateConflict("현재 예매에서 새 결제 시도를 시작할 수 없습니다");
        }
        ApprovalAttempt attempt = new ApprovalAttempt(UUID.randomUUID().toString(), pgPaymentKey, "READY", null);
        purchase.work().attempts().put(key, attempt);
        purchase.work(purchase.work().activeAttempt(key));
        return attempt;
    }

    public ApprovalAttempt attempt(String id, String buyer, String attemptId) {
        return orders.owned(id, buyer).work().attempts().values().stream()
                .filter(attempt -> attempt.attemptId().equals(attemptId)).findFirst().orElseThrow(PurchaseFailure::missing);
    }

    public boolean abandon(String id, String buyer) {
        orders.owned(id, buyer);
        resolvePendingHold(id);
        purchases.update(id, purchase -> {
            if (purchase.work().pendingHoldKey() != null) {
                throw PurchaseFailure.unavailable();
            }
            purchase.work(purchase.work().requestAbandonment());
            finishReadyAttemptWithoutDispatch(purchase);
            purchase.reservation().abandon(transmission(purchase));
            return null;
        });
        tryAdvance(id);
        Purchase updated = orders.owned(id, buyer);
        return updated.reservation().status() == Reservation.Status.ABANDONED
                && !updated.reservation().checkoutFinishPending();
    }

    @Override
    public boolean abandon(AdmittedEntry entry) {
        return abandon(entry.reservationId(), entry.buyerId());
    }

    public CancellationRequest cancel(String id, String buyer, String key) {
        ReservationOrders.requireKey(key);
        orders.owned(id, buyer);
        CancellationRequest request = purchases.update(id, purchase -> purchase.reservation()
                .requestCancellation(key, UUID.randomUUID().toString(), clock.instant())
                .orElseThrow(() -> ReservationOrders.stateConflict("현재 예매를 전량 취소할 수 없습니다")));
        tryAdvance(id);
        return cancellation(id, buyer, request.refundId());
    }

    public CancellationRequest cancellation(String id, String buyer, String refundId) {
        return orders.owned(id, buyer).reservation().snapshot().cancellations().values().stream()
                .filter(request -> request.refundId().equals(refundId)).findFirst().orElseThrow(PurchaseFailure::missing);
    }

    @Scheduled(fixedDelayString = "${ticketing.recovery.delay-ms:1000}")
    void recover() {
        if (!"split".equals(admissionMode)) {
            recoverLegacyAdmissions();
        }
        List<String> due = purchases.due(clock.instant(), recoveryCursor, RECOVERY_BATCH);
        recoveryCursor = due.size() < RECOVERY_BATCH ? "" : due.getLast();
        for (String id : due) {
            tryAdvance(id);
        }
    }

    private void recoverLegacyAdmissions() {
        List<AdmittedEntry> expired = admissions.findExpired(clock.instant(), expiryOffset, RECOVERY_BATCH);
        expiryOffset = expired.size() < RECOVERY_BATCH ? 0 : expiryOffset + expired.size();
        for (AdmittedEntry entry : expired) {
            try {
                orders.owned(entry.reservationId(), entry.buyerId());
                tryAdvance(entry.reservationId());
            } catch (RuntimeException failure) {
                log.debug("Could not recover admission {}", entry.entryId(), failure);
            }
        }
    }

    private void tryAdvance(String id) {
        tryAdvance(id, null);
    }

    private void tryAdvance(String id, ApprovalContact contact) {
        try {
            advance(id, contact);
        } catch (RuntimeException failure) {
            log.debug("Purchase {} has unfinished work", id, failure);
        }
    }

    private void advance(String id, ApprovalContact contact) {
        resolvePendingHold(id);
        applyTermination(id);
        Purchase loaded = read(id);
        Reservation reservation = loaded.reservation();
        if (reservation.hold().isPresent() && unresolved(loaded.work().activeAttempt())
                && reservation.approval().isEmpty()) {
            if ("split".equals(admissionMode)) {
                resumeSplitApproval(loaded, contact);
            } else {
                resumeApproval(loaded);
            }
        }
        applyTermination(id);
        settlePurchase(id);
        resumeRefund(read(id));
        if (read(id).work().restorationPending()) {
            restoration.restore(id);
        }
    }

    private void applyTermination(String id) {
        Purchase observed = read(id);
        if (!observed.work().abandonmentRequested() && !observed.reservation().purchaseDeadline().hasElapsedAt(clock.instant())) {
            return;
        }
        purchases.update(id, purchase -> {
            finishReadyAttemptWithoutDispatch(purchase);
            if (purchase.work().abandonmentRequested()) {
                purchase.reservation().abandon(transmission(purchase));
            } else {
                purchase.reservation().expire(clock.instant(), transmission(purchase));
            }
            return null;
        });
    }

    private static void finishReadyAttemptWithoutDispatch(Purchase purchase) {
        ApprovalAttempt attempt = purchase.work().activeAttempt();
        if (attempt != null && "READY".equals(attempt.status())) {
            purchase.work().attempts().put(purchase.work().activeAttemptId(), attempt.update("NOT_SENT", null));
        }
    }

    private void resolvePendingHold(String id) {
        String key = read(id).work().pendingHoldKey();
        if (key != null) {
            orders.completeHold(id, key);
        }
    }

    private void resumeApproval(Purchase purchase) {
        Reservation reservation = purchase.reservation();
        ApprovalAttempt attempt = purchase.work().activeAttempt();
        String id = reservation.reservationId();
        if ("READY".equals(attempt.status()) && !claimDispatch(id, attempt.attemptId())) {
            return;
        }
        HoldTarget target = holdTarget(reservation);
        String holdId = reservation.hold().orElseThrow().holdId();
        requireApplied(inventory.protect(holdId, target, attempt.attemptId()));
        Optional<PurchasePayments.ApprovalResult> result = payments.approval(reservation.orderId(), attempt.attemptId());
        if (result.isEmpty()) {
            Purchase latest = read(id);
            if (sameUnresolvedAttempt(latest, attempt.attemptId())) {
                payments.submitApproval(reservation.orderId(), attempt.attemptId(), new PurchasePayments.ApprovalInput(
                        attempt.pgPaymentKey(), reservation.orderTotal().orElseThrow().won(),
                        reservation.purchaseDeadline().value(), latest.work().abandonmentRequested()));
            }
            return;
        }
        applyApprovalReply(purchase, result.orElseThrow(), null);
    }

    private void resumeSplitApproval(Purchase purchase, ApprovalContact claimed) {
        String id = purchase.reservation().reservationId();
        String attemptId = purchase.work().activeAttempt().attemptId();
        ApprovalContact contact = claimed == null
                ? purchases.update(id, current -> claimContact(current, attemptId))
                : claimed;
        if (contact == null) {
            return;
        }
        try {
            Purchase current = read(id);
            if (!ownsContact(current, contact)) {
                return;
            }
            Reservation reservation = current.reservation();
            requireApplied(inventory.protect(reservation.hold().orElseThrow().holdId(), holdTarget(reservation),
                    contact.attemptId()));
            var result = contact.first()
                    ? submitSplitApproval(read(id), contact)
                    : payments.approval(reservation.orderId(), contact.attemptId());
            if (!contact.first() && result.isEmpty()) {
                result = submitSplitApproval(read(id), contact);
            }
            result.ifPresent(reply -> applyApprovalReply(current, reply, contact));
        } finally {
            purchases.update(id, current -> {
                if (ownsContact(current, contact)) {
                    String key = current.work().activeAttemptId();
                    current.work().attempts().put(key, current.work().activeAttempt().withContact(null));
                }
                return null;
            });
        }
    }

    private Optional<PurchasePayments.ApprovalResult> submitSplitApproval(Purchase purchase, ApprovalContact contact) {
        if (!ownsContact(purchase, contact) || !clock.instant().isBefore(contact.lease().expiresAt())) {
            return Optional.empty();
        }
        Reservation reservation = purchase.reservation();
        var input = new PurchasePayments.ApprovalInput(purchase.work().activeAttempt().pgPaymentKey(),
                reservation.orderTotal().orElseThrow().won(), reservation.purchaseDeadline().value(),
                purchase.work().abandonmentRequested());
        return payments.submitAndReadApproval(reservation.orderId(), contact.attemptId(), input);
    }

    private ApprovalContact claimContact(Purchase purchase, String attemptId) {
        if (!sameUnresolvedAttempt(purchase, attemptId)) {
            return null;
        }
        ApprovalAttempt active = purchase.work().activeAttempt();
        Instant now = clock.instant();
        if (active.contact() != null && now.isBefore(active.contact().expiresAt())) {
            return null;
        }
        boolean first = "READY".equals(active.status());
        if (first && (purchase.work().abandonmentRequested()
                || purchase.reservation().purchaseDeadline().hasElapsedAt(now))) {
            return null;
        }
        var lease = new Contact(UUID.randomUUID().toString(), now.plus(APPROVAL_CONTACT_LEASE));
        ApprovalAttempt accepted = first ? active.update("ACCEPTED", null) : active;
        purchase.work().attempts().put(purchase.work().activeAttemptId(), accepted.withContact(lease));
        return new ApprovalContact(attemptId, lease, first);
    }

    private static boolean ownsContact(Purchase purchase, ApprovalContact contact) {
        ApprovalAttempt active = purchase.work().activeAttempt();
        return active != null && contact.attemptId().equals(active.attemptId())
                && contact.lease().equals(active.contact());
    }

    private void applyApprovalReply(Purchase purchase, PurchasePayments.ApprovalResult reply, ApprovalContact contact) {
        var reservation = purchase.reservation();
        var attempt = purchase.work().activeAttempt();
        if (!reservation.orderId().equals(reply.orderId()) || !attempt.attemptId().equals(reply.attemptId())
                || !attempt.pgPaymentKey().equals(reply.pgPaymentKey())
                || reservation.orderTotal().orElseThrow().won() != reply.amountInWon()) {
            throw new IllegalStateException("결제 응답이 현재 시도와 일치하지 않습니다");
        }
        boolean decided = "APPROVED".equals(reply.status()) || "DECLINED".equals(reply.status());
        if (contact != null && decided && (reply.firstSentAt() == null
                || !reply.firstSentAt().isBefore(reservation.purchaseDeadline().value()))) {
            throw new IllegalStateException("결제 응답에 기한 내 최초 전송 근거가 없습니다");
        }
        if ("NOT_SENT".equals(reply.status())) {
            requireApplied(inventory.unprotect(reservation.hold().orElseThrow().holdId(), holdTarget(reservation),
                    attempt.attemptId()));
        }
        purchases.update(reservation.reservationId(), current -> {
            ApprovalAttempt active = current.work().activeAttempt();
            if (!sameUnresolvedAttempt(current, attempt.attemptId())
                    || (contact != null && !ownsContact(current, contact))) {
                return null;
            }
            if (decided) {
                var approval = new Reservation.ApprovalEvidence(reply.orderId(), saleEvidence(current.reservation()),
                        current.reservation().orderTotal().orElseThrow(), Reservation.ApprovalOutcome.valueOf(reply.status()));
                requireApplied(current.reservation().recordApproval(approval));
            }
            current.work().attempts().put(current.work().activeAttemptId(), active.update(reply.status(), reply.firstSentAt()));
            return null;
        });
    }

    private record PaymentStart(String attemptId, ApprovalContact contact) {
    }

    private record ApprovalContact(String attemptId, Contact lease, boolean first) {
    }

    private boolean claimDispatch(String id, String attemptId) {
        return purchases.update(id, purchase -> {
            ApprovalAttempt active = purchase.work().activeAttempt();
            if (!sameUnresolvedAttempt(purchase, attemptId) || !"READY".equals(active.status())
                    || purchase.work().abandonmentRequested() || purchase.reservation().purchaseDeadline().hasElapsedAt(clock.instant())) {
                return false;
            }
            purchase.work().attempts().put(purchase.work().activeAttemptId(), active.update("ACCEPTED", null));
            return true;
        });
    }

    private static boolean sameUnresolvedAttempt(Purchase purchase, String attemptId) {
        ApprovalAttempt active = purchase.work().activeAttempt();
        return unresolved(active) && attemptId.equals(active.attemptId());
    }

    private void settlePurchase(String id) {
        Reservation reservation = purchases.update(id, current -> {
            Reservation domain = current.reservation();
            domain.saleToConfirm().ifPresent(evidence -> {
                SaleTarget target = saleTarget(evidence);
                sales.sell(target, target);
                requireApplied(domain.confirmSale(evidence));
            });
            return domain;
        });
        reservation.holdToConsume().ifPresent(evidence -> {
            requireApplied(inventory.consume(evidence.holdId(), holdTarget(reservation)));
            purchases.update(id, current -> current.reservation().confirmHoldConsumed(evidence));
        });
        reservation.holdToRelease().ifPresent(evidence -> {
            HoldTarget target = holdTarget(reservation);
            boolean released = reservation.status() == Reservation.Status.DECLINED
                    ? inventory.rejectPayment(evidence.holdId(), target) : inventory.release(evidence.holdId(), target);
            requireApplied(released);
            purchases.update(id, current -> current.reservation().confirmHoldReleased(evidence));
        });
        if (reservation.checkoutFinishPending() && !"split".equals(admissionMode)) {
            requireApplied(settlement.finish(reservation.entryId(), read(id).buyerId(), reservation.screeningId()));
            purchases.update(id, current -> current.reservation().confirmCheckoutFinished(reservation.entryId(),
                    reservation.screeningId()));
        }
        if (reservation.status() == Reservation.Status.CONFIRMED && reservation.issuedQuantity() == 0) {
            purchases.update(id, current -> current.reservation().issueTickets());
        }
    }

    private void resumeRefund(Purchase purchase) {
        Reservation reservation = purchase.reservation();
        CancellationRequest cancellation = reservation.currentCancellation().orElse(null);
        if (cancellation == null || reservation.issuedQuantity() == 0
                || cancellation.status() == CancellationRequest.Status.APPROVED
                || cancellation.status() == CancellationRequest.Status.DECLINED) {
            return;
        }
        String id = reservation.reservationId();
        var refund = new Reservation.RefundRequest(cancellation.refundId(), id, reservation.orderId(),
                reservation.orderTotal().orElseThrow());
        var timing = reservation.refundTiming().orElseThrow();
        ApprovalAttempt approval = purchase.work().activeAttempt();
        var result = payments.refund(refund.orderId(), refund.refundId());
        if (result.isEmpty()) {
            payments.submitRefund(refund.orderId(), refund.refundId(), new PurchasePayments.RefundInput(
                    approval.pgPaymentKey(), refund.total().won(), timing.acceptedAt(), timing.refundCutoff()));
        }
        purchases.update(id, current -> {
            Reservation domain = current.reservation();
            domain.confirmRefundRequested(refund);
            result.ifPresent(reply -> {
                if (!refund.orderId().equals(reply.orderId()) || !refund.refundId().equals(reply.refundId())
                        || !approval.pgPaymentKey().equals(reply.pgPaymentKey()) || refund.total().won() != reply.amountInWon()) {
                    throw new IllegalStateException("환불 응답이 원래 신청과 일치하지 않습니다");
                }
                current.work().refundStatuses().put(refund.refundId(), reply.status());
                if ("DECLINED".equals(reply.status())) {
                    domain.recordRefundDeclined(refund);
                }
                if ("APPROVED".equals(reply.status()) && domain.cancelTicketsAfterRefundApproval(refund, domain.issuedQuantity())) {
                    current.work(current.work().restorationPending(true));
                    events.publishEvent(new SalesRestorationRequested(id));
                }
            });
            return null;
        });
    }

    private Purchase read(String id) {
        return purchases.find(id).orElseThrow(PurchaseFailure::missing);
    }

    private ApprovalTransmission transmission(Purchase purchase) {
        ApprovalAttempt active = purchase.work().activeAttempt();
        if (active == null || "NOT_SENT".equals(active.status())) {
            return ApprovalTransmission.NOT_SENT;
        }
        return active.firstSentAt() == null ? ApprovalTransmission.UNKNOWN : ApprovalTransmission.SENT;
    }

    private static boolean unresolved(ApprovalAttempt attempt) {
        return attempt != null && !"NOT_SENT".equals(attempt.status()) && !"APPROVED".equals(attempt.status())
                && !"DECLINED".equals(attempt.status());
    }

    private static Reservation.SaleEvidence saleEvidence(Reservation reservation) {
        var hold = reservation.hold().orElseThrow();
        return new Reservation.SaleEvidence(hold.holdId(), hold.screeningId(), hold.reservationId(), hold.quantity());
    }

    static SaleTarget saleTarget(Reservation.SaleEvidence evidence) {
        return new SaleTarget(evidence.holdId(), evidence.screeningId(), evidence.reservationId(),
                new TicketQuantity(evidence.quantity()));
    }

    private static HoldTarget holdTarget(Reservation reservation) {
        var hold = reservation.hold().orElseThrow();
        return new HoldTarget(hold.screeningId(), hold.reservationId(), hold.selectionVersion(),
                new TicketQuantity(hold.quantity()));
    }

    private static void requireApplied(boolean applied) {
        if (!applied) {
            throw new IllegalStateException("저장된 원거래 근거와 후속 처리 결과가 일치하지 않습니다");
        }
    }

    public record SalesRestorationRequested(String reservationId) {
    }
}
