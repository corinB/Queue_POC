package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import com.example.ticketing.availability.inventory.infrastructure.JpaTicketStockStore;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork.Outcome;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWorkStore;
import com.example.ticketing.availability.reservation.application.PurchaseRepository;
import com.example.ticketing.availability.reservation.application.PurchaseWork;
import com.example.ticketing.availability.reservation.domain.model.CancellationRequest;
import com.example.ticketing.availability.reservation.domain.model.Reservation;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

@Repository
class JpaPurchaseRepository implements PurchaseRepository {
    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CheckoutReleaseWorkStore releases;
    private final JpaTicketStockStore stock;
    private final Clock clock;
    private final boolean splitAdmission;

    JpaPurchaseRepository(EntityManager entityManager, JdbcTemplate jdbc, ObjectMapper json,
                          CheckoutReleaseWorkStore releases, JpaTicketStockStore stock, Clock clock,
                          @Value("${ticketing.admission.mode:legacy}") String admissionMode) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.json = json;
        this.releases = releases;
        this.stock = stock;
        this.clock = clock;
        this.splitAdmission = "split".equals(admissionMode);
    }

    @Transactional(readOnly = true)
    public Optional<Purchase> find(String reservationId) {
        return Optional.ofNullable(entityManager.find(ReservationRow.class, reservationId)).map(this::decode);
    }

    @Transactional
    public void initialize(AdmittedEntry entry) {
        Reservation reservation = Reservation.create(entry.reservationId(), entry.entryId(), entry.screeningId(),
                entry.orderId(), entry.admittedAt(), entry.screeningClosesAt());
        if (!reservation.purchaseDeadline().value().equals(entry.purchaseDeadline())) {
            throw new IllegalStateException("입장과 예매의 최초 기한이 일치하지 않습니다");
        }
        jdbc.update("""
                INSERT INTO reservation_state (reservation_id, entry_id, order_id, screening_id, buyer_id, deadline,
                    state, work, pending)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, true)
                ON CONFLICT (reservation_id) DO NOTHING
                """, entry.reservationId(), entry.entryId(), entry.orderId(), entry.screeningId(), entry.buyerId(),
                entry.purchaseDeadline().atOffset(ZoneOffset.UTC), json.writeValueAsString(reservation.snapshot()),
                json.writeValueAsString(PurchaseWork.empty()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public <T> T update(String reservationId, Function<Purchase, T> command) {
        ReservationRow row = entityManager.find(ReservationRow.class, reservationId);
        if (row == null) {
            throw new IllegalStateException("최초 예매가 저장되지 않았습니다");
        }
        Purchase purchase = decode(row);
        T result = command.apply(purchase);
        var state = purchase.reservation().snapshot();
        boolean releaseTracked = splitAdmission && recordRelease(purchase, state);
        row.state = json.writeValueAsString(state);
        row.work = json.writeValueAsString(purchase.work());
        row.pending = needsWork(purchase, releaseTracked);
        row.actionable = row.pending && actionable(purchase);
        entityManager.flush();
        return result;
    }

    @Transactional(readOnly = true)
    public List<String> due(Instant now, String afterId, int limit) {
        return jdbc.queryForList("""
                SELECT reservation_id FROM reservation_state
                WHERE pending AND reservation_id > ? AND (deadline <= ? OR actionable)
                ORDER BY reservation_id LIMIT ?
                """, String.class, afterId, now.atOffset(ZoneOffset.UTC), limit);
    }

    @Transactional(readOnly = true)
    public int pendingReturns(String screeningId) {
        Integer pending = jdbc.queryForObject("""
                SELECT coalesce(sum((state::jsonb ->> 'issuedQuantity')::integer), 0)
                FROM reservation_state
                WHERE screening_id = ? AND state::jsonb ->> 'saleRestored' = 'false'
                  AND (state::jsonb -> 'cancellations' -> (state::jsonb ->> 'currentCancellationId') ->> 'status')
                    IN ('REQUESTED', 'REFUND_PENDING', 'APPROVED')
                """, Integer.class, screeningId);
        return pending == null ? 0 : pending;
    }

    @Transactional(readOnly = true)
    public int pendingRedisReturns(String screeningId) {
        Integer pending = jdbc.queryForObject("""
                SELECT coalesce(sum((state::jsonb ->> 'issuedQuantity')::integer), 0)
                FROM reservation_state
                WHERE screening_id = ?
                  AND ((state::jsonb -> 'cancellations' -> (state::jsonb ->> 'currentCancellationId') ->> 'status')
                    IN ('REQUESTED', 'REFUND_PENDING') OR work::jsonb ->> 'restorationPending' = 'true')
                """, Integer.class, screeningId);
        return pending == null ? 0 : pending;
    }

    private Purchase decode(ReservationRow row) {
        return new Purchase(row.buyerId, Reservation.restore(json.readValue(row.state, Reservation.Snapshot.class)),
                json.readValue(row.work, PurchaseWork.class));
    }

    private boolean recordRelease(Purchase purchase, Reservation.Snapshot state) {
        if (!purchase.reservation().checkoutFinishPending()) {
            return false;
        }
        Outcome outcome = switch (state.status()) {
            case CONFIRMED -> Outcome.SOLD;
            case DECLINED -> Outcome.DECLINED;
            case EXPIRED -> Outcome.EXPIRED;
            case ABANDONED -> Outcome.ABANDONED;
            default -> null;
        };
        if (outcome == null || !hasSplitAdmission(state, purchase.buyerId())) {
            return false;
        }
        if (outcome == Outcome.SOLD) {
            var hold = state.hold();
            var sale = new SaleTarget(hold.holdId(), state.screeningId(), state.reservationId(),
                    new TicketQuantity(hold.quantity()));
            if (stock.findReceipt(hold.holdId()).filter(receipt -> receipt.target().equals(sale)).isEmpty()) {
                throw new IllegalStateException("정원 반환 근거의 원래 판매를 찾을 수 없습니다");
            }
        }
        releases.record(new CheckoutReleaseWork(state.entryId(), state.screeningId(), purchase.buyerId(),
                state.reservationId(), state.orderId(), outcome, clock.instant(), UUID.randomUUID().toString()));
        return true;
    }

    private boolean hasSplitAdmission(Reservation.Snapshot state, String buyerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM admission_preparation
                    WHERE entry_id = ? AND screening_id = ? AND buyer_id = ? AND reservation_id = ?
                        AND status = 'ADMITTED'
                )
                """, Boolean.class, state.entryId(), state.screeningId(), buyerId, state.reservationId()));
    }

    private boolean needsWork(Purchase purchase, boolean releaseTracked) {
        Reservation reservation = purchase.reservation();
        boolean checkoutPending = reservation.checkoutFinishPending() && !releaseTracked;
        return switch (reservation.status()) {
            case QUANTITY_UNSELECTED, QUANTITY_SELECTED, FULLY_HELD, AWAITING_APPROVAL_OUTCOME -> true;
            case ABANDONED, EXPIRED, DECLINED -> checkoutPending
                    || reservation.holdToRelease().isPresent();
            case CONFIRMED -> reservation.issuedQuantity() == 0 || checkoutPending
                    || reservation.holdToConsume().isPresent() || reservation.currentCancellation()
                    .filter(cancel -> cancel.status() != CancellationRequest.Status.DECLINED).isPresent();
            case CANCELLED -> purchase.work().restorationPending() || reservation.saleToRestore().isPresent();
        };
    }

    private boolean actionable(Purchase purchase) {
        PurchaseWork work = purchase.work();
        if (work.pendingHoldKey() != null || work.activeAttempt() != null && !"NOT_SENT".equals(work.activeAttempt().status())) {
            return true;
        }
        return switch (purchase.reservation().status()) {
            case QUANTITY_UNSELECTED, QUANTITY_SELECTED, FULLY_HELD -> false;
            default -> true;
        };
    }
}

@Entity
@Table(name = "reservation_state")
class ReservationRow {
    @Id
    @Column(name = "reservation_id")
    String id;

    @Column(name = "buyer_id", nullable = false)
    String buyerId;

    @Column(nullable = false, columnDefinition = "text")
    String state;

    @Column(nullable = false, columnDefinition = "text")
    String work;

    @Column(nullable = false)
    boolean pending;

    @Column(nullable = false)
    boolean actionable;

    @Version
    long version;
}
