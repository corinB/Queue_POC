package com.example.ticketing.booking.admission.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import com.example.ticketing.booking.admission.application.AdmissionPreparationGateway.Observation;
import com.example.ticketing.booking.admission.application.AdmissionStore.Work;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AdmissionRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(AdmissionRecovery.class);
    private static final int BATCH_SIZE = 32;

    private final AdmissionStore store;
    private final AdmissionPreparationGateway availability;
    private final Clock clock;
    private final Duration retryDelay;

    public AdmissionRecovery(AdmissionStore store, AdmissionPreparationGateway availability, Clock clock,
                             @Value("${ticket.admission.recovery-delay-ms:250}") long delayMillis) {
        this.store = store;
        this.availability = availability;
        this.clock = clock;
        this.retryDelay = Duration.ofMillis(delayMillis);
    }

    @Scheduled(fixedDelayString = "${ticket.admission.recovery-delay-ms:250}")
    public void processDue() {
        try {
            for (String entryId : store.due(clock.instant(), BATCH_SIZE)) {
                recover(entryId, false);
            }
        } catch (DataAccessException failure) {
            LOG.warn("Admission recovery could not access Redis", failure);
        }
    }

    boolean recover(String entryId, boolean newlyClaimed) {
        var pending = store.work(entryId, clock.instant());
        if (pending.isEmpty()) {
            return true;
        }
        Work work = pending.get();
        if ("ADMITTED".equals(work.status())) {
            return handOffCancellation(work);
        }

        Observation result = newlyClaimed && "PREPARING".equals(work.status())
                ? availability.prepare(work)
                : availability.lookup(work);

        if (recordOutcome(work, result)) {
            return recoverCancellationIfNeeded(work.entryId());
        }
        if ("PREPARATION_CLOSING".equals(work.status())) {
            if (result.httpStatus() == 200 || result.httpStatus() == 404) {
                result = availability.close(work);
            }
        } else if ("PREPARING".equals(work.status())) {
            if (!newlyClaimed && result.httpStatus() == 404) {
                result = availability.prepare(work);
            }
            if (result.hasStatus("PREPARED")) {
                var authorized = store.requestConfirmation(work.entryId(), clock.instant());
                if (authorized.isPresent()) {
                    result = availability.confirm(authorized.get());
                }
            }
        }

        if (recordOutcome(work, result)) {
            return recoverCancellationIfNeeded(work.entryId());
        }
        store.retry(work, clock.instant().plus(retryDelay));
        return false;
    }

    private boolean recoverCancellationIfNeeded(String entryId) {
        return store.work(entryId, clock.instant())
                .filter(work -> "ADMITTED".equals(work.status()) && work.cancelRequested())
                .map(this::handOffCancellation)
                .orElse(true);
    }

    private boolean recordOutcome(Work work, Observation result) {
        Instant now = clock.instant();
        if (result.hasStatus("ADMITTED")) {
            var outcome = result.preparation();
            if (outcome.reservationId() != null && !outcome.reservationId().isBlank()
                    && outcome.admittedAt() != null && outcome.purchaseDeadline() != null
                    && outcome.admittedAt().isBefore(outcome.purchaseDeadline())) {
                return store.confirmed(work, outcome.reservationId(), outcome.admittedAt(),
                        outcome.purchaseDeadline(), now);
            }
        }
        return result.hasStatus("CLOSED") && store.closed(work, now);
    }

    private boolean handOffCancellation(Work work) {
        if (!work.cancelRequested()) {
            return true;
        }
        int status = availability.abandon(work);
        if (status == 200 || status == 202) {
            store.cancellationHandedOff(work, clock.instant());
            return status == 200;
        }
        store.retry(work, clock.instant().plus(retryDelay));
        return false;
    }
}
