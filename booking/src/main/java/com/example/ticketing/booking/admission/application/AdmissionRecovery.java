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
import reactor.core.publisher.Mono;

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
                // The scheduled thread waits so the fixed delay starts after the whole pass.
                recover(entryId, false).block();
            }
        } catch (DataAccessException failure) {
            LOG.warn("Admission recovery could not access Redis", failure);
        }
    }

    Mono<Boolean> recover(String entryId, boolean newlyClaimed) {
        return store.work(entryId, clock.instant()).flatMap(pending -> pending
                .map(work -> recover(work, newlyClaimed)).orElseGet(() -> Mono.just(true)));
    }

    private Mono<Boolean> recover(Work work, boolean newlyClaimed) {
        if ("ADMITTED".equals(work.status())) {
            return handOffCancellation(work);
        }

        Mono<Observation> initial = newlyClaimed && "PREPARING".equals(work.status())
                ? availability.prepare(work)
                : availability.lookup(work);
        return initial.flatMap(result -> recordOutcome(work, result).flatMap(recorded -> {
            if (recorded) {
                return recoverCancellationIfNeeded(work.entryId());
            }
            return advance(work, result, newlyClaimed)
                    .flatMap(outcome -> recordOutcome(work, outcome))
                    .flatMap(complete -> complete ? recoverCancellationIfNeeded(work.entryId())
                            : store.retry(work, clock.instant().plus(retryDelay)).thenReturn(false));
        }));
    }

    private Mono<Observation> advance(Work work, Observation result, boolean newlyClaimed) {
        if ("PREPARATION_CLOSING".equals(work.status())) {
            if (result.httpStatus() == 200 || result.httpStatus() == 404) {
                return availability.close(work);
            }
        } else if ("PREPARING".equals(work.status())) {
            var preparation = !newlyClaimed && result.httpStatus() == 404
                    ? availability.prepare(work) : Mono.just(result);
            return preparation.flatMap(state -> {
                if (!state.hasStatus("PREPARED")) {
                    return Mono.just(state);
                }
                return store.requestConfirmation(work.entryId(), clock.instant())
                        .flatMap(authorized -> authorized.map(availability::confirm).orElseGet(() -> Mono.just(state)));
            });
        }
        return Mono.just(result);
    }

    private Mono<Boolean> recoverCancellationIfNeeded(String entryId) {
        return store.work(entryId, clock.instant()).flatMap(pending -> pending
                .filter(work -> "ADMITTED".equals(work.status()) && work.cancelRequested())
                .map(this::handOffCancellation)
                .orElseGet(() -> Mono.just(true)));
    }

    private Mono<Boolean> recordOutcome(Work work, Observation result) {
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
        return result.hasStatus("CLOSED") ? store.closed(work, now) : Mono.just(false);
    }

    private Mono<Boolean> handOffCancellation(Work work) {
        if (!work.cancelRequested()) {
            return Mono.just(true);
        }
        return availability.abandon(work).flatMap(status -> {
            if (status == 200 || status == 202) {
                return store.cancellationHandedOff(work, clock.instant()).thenReturn(status == 200);
            }
            return store.retry(work, clock.instant().plus(retryDelay)).thenReturn(false);
        });
    }
}
