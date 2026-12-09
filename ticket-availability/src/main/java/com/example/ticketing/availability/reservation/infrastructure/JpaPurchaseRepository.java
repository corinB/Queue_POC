package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.admission.application.AdmittedEntry;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

@Repository
class JpaPurchaseRepository implements PurchaseRepository {
    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    JpaPurchaseRepository(EntityManager entityManager, JdbcTemplate jdbc, ObjectMapper json) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.json = json;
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
        row.state = json.writeValueAsString(purchase.reservation().snapshot());
        row.work = json.writeValueAsString(purchase.work());
        row.pending = needsWork(purchase);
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

    private boolean needsWork(Purchase purchase) {
        Reservation reservation = purchase.reservation();
        return switch (reservation.status()) {
            case QUANTITY_UNSELECTED, QUANTITY_SELECTED, FULLY_HELD, AWAITING_APPROVAL_OUTCOME -> true;
            case ABANDONED, EXPIRED, DECLINED -> reservation.checkoutFinishPending()
                    || reservation.holdToRelease().isPresent();
            case CONFIRMED -> reservation.issuedQuantity() == 0 || reservation.checkoutFinishPending()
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
