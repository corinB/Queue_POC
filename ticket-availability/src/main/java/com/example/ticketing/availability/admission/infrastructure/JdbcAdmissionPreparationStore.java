package com.example.ticketing.availability.admission.infrastructure;

import com.example.ticketing.availability.admission.application.AdmissionPreparationStore;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Confirmation;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class JdbcAdmissionPreparationStore implements AdmissionPreparationStore {
    private static final String SELECT = "SELECT * FROM admission_preparation WHERE entry_id = ?";
    private final JdbcTemplate jdbc;

    @Override
    public Optional<Stored> find(String entryId) {
        return jdbc.query(SELECT, this::decode, entryId).stream().findFirst();
    }

    @Override
    public Optional<Stored> lock(String entryId) {
        return jdbc.query(SELECT + " FOR UPDATE", this::decode, entryId).stream().findFirst();
    }

    @Override
    public void insertIfAbsent(AdmissionPreparation preparation, Instant observedAt) {
        Identity identity = preparation.identity();
        jdbc.update("""
                INSERT INTO admission_preparation (entry_id, screening_id, buyer_id, status, observed_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (entry_id) DO NOTHING
                """, identity.entryId(), identity.screeningId(), identity.buyerId(),
                preparation.status().name(), observedAt.atOffset(ZoneOffset.UTC));
    }

    @Override
    public void save(Stored state) {
        AdmissionPreparation preparation = state.preparation();
        Confirmation confirmation = preparation.confirmation().orElse(null);
        jdbc.update("""
                UPDATE admission_preparation
                SET status = ?, observed_at = ?, reservation_id = ?, admitted_at = ?, purchase_deadline = ?
                WHERE entry_id = ?
                """, preparation.status().name(), state.observedAt().atOffset(ZoneOffset.UTC),
                confirmation == null ? null : confirmation.reservationId(),
                confirmation == null ? null : confirmation.admittedAt().toString(),
                state.purchaseDeadline() == null ? null : state.purchaseDeadline().toString(),
                preparation.identity().entryId());
    }

    private Stored decode(ResultSet row, int rowNumber) throws SQLException {
        Identity identity = new Identity(row.getString("entry_id"), row.getString("screening_id"), row.getString("buyer_id"));
        Status status = Status.valueOf(row.getString("status"));
        Confirmation confirmation = status == Status.ADMITTED
                ? new Confirmation(row.getString("reservation_id"), Instant.parse(row.getString("admitted_at")))
                : null;
        Instant deadline = status == Status.ADMITTED ? Instant.parse(row.getString("purchase_deadline")) : null;
        return new Stored(AdmissionPreparation.restore(identity, status, confirmation),
                row.getObject("observed_at", OffsetDateTime.class).toInstant(), deadline);
    }
}
