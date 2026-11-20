package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork.Outcome;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWorkStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Repository
class JdbcCheckoutReleaseWorkStore implements CheckoutReleaseWorkStore {
    private final JdbcClient jdbc;

    JdbcCheckoutReleaseWorkStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(CheckoutReleaseWork work) {
        int inserted = jdbc.sql("""
                INSERT INTO checkout_release_work
                    (entry_id, screening_id, buyer_id, reservation_id, order_id, outcome, occurred_at, event_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (entry_id) DO NOTHING
                """)
                .params(work.entryId(), work.screeningId(), work.buyerId(), work.reservationId(), work.orderId(),
                        work.outcome().name(), work.occurredAt().atOffset(ZoneOffset.UTC), work.eventId()).update();
        if (inserted == 0) {
            boolean sameFacts = jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM checkout_release_work WHERE entry_id = ? AND screening_id = ?
                            AND buyer_id = ? AND reservation_id = ? AND order_id = ? AND outcome = ?
                    )
                    """).params(work.entryId(), work.screeningId(), work.buyerId(), work.reservationId(),
                            work.orderId(), work.outcome().name()).query(Boolean.class).single();
            if (!sameFacts) {
                throw new IllegalStateException("정원 반환 근거가 원래 신청의 기록과 일치하지 않습니다");
            }
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<CheckoutReleaseWork> pending(CheckoutReleaseWork after, int limit) {
        String cursor = after == null ? "" : " AND (w.occurred_at, w.entry_id) > (:afterTime, :afterEntry)";
        var query = jdbc.sql("""
                SELECT w.* FROM checkout_release_work w
                JOIN reservation_state r ON r.reservation_id = w.reservation_id
                WHERE w.registered_at IS NULL AND
                    (w.outcome = 'SOLD' OR r.state::jsonb ->> 'hold' IS NULL
                        OR r.state::jsonb ->> 'holdReleased' = 'true')
                """ + cursor + " ORDER BY w.occurred_at, w.entry_id LIMIT :pageLimit")
                .param("pageLimit", limit);
        if (after != null) {
            query.param("afterTime", after.occurredAt().atOffset(ZoneOffset.UTC))
                    .param("afterEntry", after.entryId());
        }
        return query.query(JdbcCheckoutReleaseWorkStore::read).list();
    }

    @Override
    @Transactional
    public void markRegistered(CheckoutReleaseWork work, Instant registeredAt) {
        jdbc.sql("""
                UPDATE checkout_release_work SET registered_at = ?
                WHERE entry_id = ? AND event_id = ? AND registered_at IS NULL
                """).params(registeredAt.atOffset(ZoneOffset.UTC), work.entryId(), work.eventId()).update();
    }

    private static CheckoutReleaseWork read(ResultSet row, int index) throws SQLException {
        return new CheckoutReleaseWork(row.getString("entry_id"), row.getString("screening_id"),
                row.getString("buyer_id"), row.getString("reservation_id"), row.getString("order_id"),
                Outcome.valueOf(row.getString("outcome")), row.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                row.getString("event_id"));
    }
}
