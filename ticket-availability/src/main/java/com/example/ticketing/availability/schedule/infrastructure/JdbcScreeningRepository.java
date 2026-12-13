package com.example.ticketing.availability.schedule.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import com.example.ticketing.availability.schedule.application.ScreeningRegistration;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore;
import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.repository.ScreeningRepository;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningTimes;
import com.example.ticketing.availability.schedule.domain.vo.TotalAllocation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcScreeningRepository implements ScreeningRepository, ScreeningRegistrationStore {
    private final JdbcClient jdbc;
    private final ScreeningRows rows;

    public JdbcScreeningRepository(JdbcClient jdbc, ScreeningRows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    @Override
    public Optional<Screening> find(ScreeningId screeningId) {
        return rows.findById(screeningId.value()).map(ScreeningRow::toDomain);
    }

    @Override
    @Transactional
    public Opening record(ScreeningRegistration registration, int capacity, int waitingLimit) {
        Screening first = registration.toScreening();
        int inserted = jdbc.sql("""
                INSERT INTO screening
                    (screening_id, opens_at, closes_at, starts_at, total_quantity, registered_at,
                     checkout_capacity, waiting_limit)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (screening_id) DO NOTHING
                """).params(first.id().value(), utc(first.times().opensAt()), utc(first.times().closesAt()),
                        utc(first.times().startsAt()), first.totalAllocation().value(), utc(first.registeredAt()),
                        capacity, waitingLimit).update();
        if (inserted == 1) {
            jdbc.sql("INSERT INTO screening_stock (screening_id, total_quantity, sold_quantity) VALUES (?, ?, 0)")
                    .params(first.id().value(), first.totalAllocation().value()).update();
        }
        Opening current = jdbc.sql("SELECT * FROM screening WHERE screening_id = ? FOR UPDATE")
                .param(first.id().value())
                .query((rs, row) -> new Opening(readScreening(rs), rs.getInt("checkout_capacity"),
                        rs.getInt("waiting_limit"), false)).single();
        boolean conflict = !registration.matches(current.screening());
        String material = first.id().value() + "\n" + first.times() + "\n" + first.totalAllocation().value()
                + "\n" + first.registeredAt();
        int newEvent = jdbc.sql("""
                INSERT INTO screening_inbox (event_id, screening_id, payload, state)
                VALUES (?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING
                """).params(registration.eventId(), first.id().value(), material,
                        conflict ? "CONFLICT" : "PENDING").update();
        if (newEvent == 0) {
            boolean sameEvent = jdbc.sql("""
                    SELECT payload = ? AND state <> 'CONFLICT' FROM screening_inbox WHERE event_id = ?
                    """).params(material, registration.eventId()).query(Boolean.class).single();
            conflict |= !sameEvent;
        }
        if (conflict) {
            // This row also preserves evidence when a delivery reused an existing event ID.
            jdbc.sql("""
                    INSERT INTO screening_inbox_conflict (event_id, screening_id, payload)
                    VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(registration.eventId(), first.id().value(), material).update();
            if (inserted == 1) {
                jdbc.sql("DELETE FROM screening_stock WHERE screening_id = ?").param(first.id().value()).update();
                jdbc.sql("DELETE FROM screening WHERE screening_id = ?").param(first.id().value()).update();
            }
        }
        return new Opening(current.screening(), current.capacity(), current.waitingLimit(), conflict);
    }

    @Override
    @Transactional
    public void complete(String eventId, String screeningId, Runnable initializeRuntime) {
        boolean alreadyOpened = jdbc.sql("SELECT opened FROM screening WHERE screening_id = ? FOR UPDATE")
                .param(screeningId).query(Boolean.class).single();
        if (!alreadyOpened) {
            initializeRuntime.run();
            jdbc.sql("UPDATE screening SET opened = true WHERE screening_id = ?").param(screeningId).update();
        }
        jdbc.sql("UPDATE screening_inbox SET state = 'COMPLETE' WHERE event_id = ? AND state = 'PENDING'")
                .param(eventId).update();
    }

    @Override
    public boolean wasOpened(String screeningId) {
        return jdbc.sql("SELECT opened FROM screening WHERE screening_id = ?")
                .param(screeningId).query(Boolean.class).optional().orElse(false);
    }

    @Override
    public List<PendingOpening> pending(int limit) {
        return jdbc.sql("""
                SELECT i.event_id, s.* FROM screening_inbox i
                JOIN screening s ON s.screening_id = i.screening_id
                WHERE i.state = 'PENDING' ORDER BY i.event_id LIMIT ?
                """).param(limit).query((rs, row) -> new PendingOpening(rs.getString("event_id"),
                        new Opening(readScreening(rs), rs.getInt("checkout_capacity"),
                                rs.getInt("waiting_limit"), false))).list();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<BookingReadiness> pendingBookingReadiness(Instant now, BookingReadiness after, int limit) {
        Instant afterClosesAt = after == null ? now : after.closesAt();
        String afterScreeningId = after == null ? "" : after.screeningId();
        return jdbc.sql("""
                SELECT screening_id, total_quantity, closes_at FROM screening
                WHERE opened AND NOT booking_readiness_published AND closes_at > ?
                  AND (closes_at, screening_id) > (?, ?)
                ORDER BY closes_at, screening_id LIMIT ?
                """).params(utc(now), utc(afterClosesAt), afterScreeningId, limit)
                .query((rs, row) -> new BookingReadiness(rs.getString("screening_id"),
                        rs.getInt("total_quantity"), instant(rs, "closes_at"))).list();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markBookingReadinessPublished(String screeningId) {
        jdbc.sql("""
                UPDATE screening SET booking_readiness_published = true
                WHERE screening_id = ? AND opened AND NOT booking_readiness_published
                """).param(screeningId).update();
    }

    @Override
    public int capacity(String screeningId) {
        return jdbc.sql("SELECT checkout_capacity FROM screening WHERE screening_id = ?")
                .param(screeningId).query(Integer.class).single();
    }

    @Override
    public boolean hasScheduleConflict(String screeningId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM screening_inbox_conflict WHERE screening_id = ?)")
                .param(screeningId).query(Boolean.class).single();
    }

    private static Screening readScreening(ResultSet rs) throws SQLException {
        return Screening.register(new ScreeningId(rs.getString("screening_id")),
                new ScreeningTimes(instant(rs, "opens_at"), instant(rs, "closes_at"), instant(rs, "starts_at")),
                new TotalAllocation(rs.getInt("total_quantity")), instant(rs, "registered_at"));
    }

    private static Instant instant(ResultSet rs, String field) throws SQLException {
        return rs.getObject(field, OffsetDateTime.class).toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
