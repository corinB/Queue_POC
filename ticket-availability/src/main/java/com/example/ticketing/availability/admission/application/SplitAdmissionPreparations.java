package com.example.ticketing.availability.admission.application;

import com.example.ticketing.availability.admission.application.AdmissionPreparationStore.Stored;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Identity;
import com.example.ticketing.availability.admission.domain.model.AdmissionPreparation.Status;
import com.example.ticketing.availability.reservation.application.PurchaseRepository;
import com.example.ticketing.availability.reservation.domain.vo.PurchaseDeadline;
import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.repository.ScreeningRepository;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
public class SplitAdmissionPreparations {
    private final AdmissionPreparationStore store;
    private final ScreeningRepository screenings;
    private final PurchaseRepository purchases;
    private final Clock clock;

    @Transactional
    public Stored prepare(Identity identity) {
        return lockOrInsert(AdmissionPreparation.prepare(identity));
    }

    @Transactional(readOnly = true)
    public Stored get(String entryId) {
        return store.find(entryId).orElseThrow(NotFound::new);
    }

    @Transactional
    public Stored confirm(Identity identity, Instant admittedAt) {
        Stored current = store.lock(identity.entryId()).orElseThrow(NotFound::new);
        AdmissionPreparation preparation = current.preparation();
        preparation.requireIdentity(identity);
        if (preparation.status() == Status.ADMITTED) {
            preparation.requireConfirmedAt(admittedAt);
            return current;
        }

        Instant closesAt = screening(identity.screeningId()).times().closesAt();
        Instant now = clock.instant();
        var confirmation = preparation.confirm(admittedAt, now, closesAt, UUID.randomUUID().toString());
        Instant deadline = PurchaseDeadline.fromAdmission(confirmation.admittedAt(), closesAt).value();
        purchases.initialize(new AdmittedEntry(identity.entryId(), identity.buyerId(), identity.screeningId(),
                confirmation.reservationId(), UUID.randomUUID().toString(), confirmation.admittedAt(), closesAt, deadline));
        Stored admitted = new Stored(preparation, now.truncatedTo(ChronoUnit.MICROS), deadline);
        store.save(admitted);
        return admitted;
    }

    @Transactional
    public Stored close(Identity identity) {
        Stored current = lockOrInsert(AdmissionPreparation.closed(identity));
        AdmissionPreparation preparation = current.preparation();
        Status before = preparation.status();
        preparation.close();
        if (before == Status.CLOSED) {
            return current;
        }
        Stored closed = new Stored(preparation, clock.instant().truncatedTo(ChronoUnit.MICROS), null);
        store.save(closed);
        return closed;
    }

    private Stored lockOrInsert(AdmissionPreparation initial) {
        Identity identity = initial.identity();
        Stored current = store.lock(identity.entryId()).orElseGet(() -> {
            screening(identity.screeningId());
            store.insertIfAbsent(initial, clock.instant());
            return store.lock(identity.entryId()).orElseThrow();
        });
        current.preparation().requireIdentity(identity);
        return current;
    }

    public Screening screening(String screeningId) {
        return screenings.find(new ScreeningId(screeningId)).orElseThrow(NotFound::new);
    }

    public static final class NotFound extends RuntimeException {
    }
}
