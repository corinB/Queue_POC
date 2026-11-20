package com.example.ticketing.booking.admission.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import com.example.ticketing.booking.admission.application.AdmissionStore.Candidate;
import com.example.ticketing.booking.admission.application.AdmissionStore.Result;
import com.example.ticketing.booking.admission.domain.vo.QueueExpiry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class QueueAdmission {
    private final AdmissionStore store;
    private final AdmissionPreparationGateway availability;
    private final AdmissionRecovery recovery;
    private final Clock clock;
    private final Duration requestTolerance;
    private final AdmissionEntryWindow<Candidate, Result> entryWindow = new AdmissionEntryWindow<>();

    public QueueAdmission(AdmissionStore store, AdmissionPreparationGateway availability, AdmissionRecovery recovery,
                          Clock clock, @Value("${ticketing.admission.request-tolerance:5s}") Duration requestTolerance) {
        this.store = store;
        this.availability = availability;
        this.recovery = recovery;
        this.clock = clock;
        this.requestTolerance = requestTolerance;
    }

    public Result join(String screeningId, String buyerId, String key) {
        String entryId = UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        Instant now = clock.instant();
        Result known = store.join(entryId, token, buyerId, screeningId, key, now,
                QueueExpiry.startingAt(now).value(), false);
        if (!"NEEDS_READINESS".equals(known.code())) {
            return known;
        }
        boolean ready = availability.ready(screeningId);
        now = clock.instant();
        Result finalAttempt = store.join(entryId, token, buyerId, screeningId, key, now,
                QueueExpiry.startingAt(now).value(), ready);
        return "NEEDS_READINESS".equals(finalAttempt.code())
                ? new Result("UNAVAILABLE", null, null, false)
                : finalAttempt;
    }

    public Result get(String entryId, String buyerId, String token) {
        return store.get(entryId, buyerId, token, clock.instant());
    }

    public Result poll(String entryId, String buyerId, String token, String key, Instant requestedAt) {
        var candidate = new Candidate(entryId, buyerId, token, key);
        Instant receivedAt = clock.instant();
        boolean validTime = Duration.between(requestedAt, receivedAt).abs().compareTo(requestTolerance) <= 0;
        Instant expiry = validTime ? QueueExpiry.startingAt(receivedAt).value() : null;
        Result result = store.heartbeat(candidate, requestedAt, receivedAt, expiry);
        boolean attemptingPreparation = "HEARTBEAT".equals(result.code());
        if (attemptingPreparation) {
            String screeningId = result.entry().screeningId();
            result = result.windowEligible()
                    ? entryWindow.submit(screeningId, candidate,
                            candidates -> store.prepareBatch(screeningId, candidates, clock.instant()),
                            () -> store.prepare(candidate, clock.instant()))
                    : store.prepare(candidate, clock.instant());
        }
        boolean claimed = "CLAIMED".equals(result.code());
        if (claimed || "RECOVER".equals(result.code())) {
            recovery.recover(entryId, claimed);
            return store.finishPoll(candidate, clock.instant());
        }
        return result;
    }

    public Result withdraw(String entryId, String buyerId, String token) {
        Result result = store.withdraw(entryId, buyerId, token, clock.instant());
        if (!"RECOVER".equals(result.code())) {
            return result;
        }
        boolean resolved = recovery.recover(entryId, false);
        Result current = get(entryId, buyerId, token);
        if (!resolved && "OK".equals(current.code()) && !"ENDED".equals(current.entry().status())) {
            return new Result("PENDING", current.entry(), null, false);
        }
        return current;
    }
}
