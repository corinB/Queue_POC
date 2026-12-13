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
import reactor.core.publisher.Mono;

@Service
public class QueueAdmission {
    private final AdmissionStore store;
    private final AdmissionRecovery recovery;
    private final Clock clock;
    private final Duration requestTolerance;
    private final AdmissionEntryWindow<Candidate, Result> entryWindow = new AdmissionEntryWindow<>();

    public QueueAdmission(AdmissionStore store, AdmissionRecovery recovery,
                          Clock clock, @Value("${ticketing.admission.request-tolerance:5s}") Duration requestTolerance) {
        this.store = store;
        this.recovery = recovery;
        this.clock = clock;
        this.requestTolerance = requestTolerance;
    }

    public Mono<Result> join(String screeningId, String buyerId, String key) {
        String entryId = UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        Instant now = clock.instant();
        return store.join(entryId, token, buyerId, screeningId, key, now,
                QueueExpiry.startingAt(now).value());
    }

    public Mono<Result> get(String entryId, String buyerId, String token) {
        return store.get(entryId, buyerId, token, clock.instant());
    }

    public Mono<Result> poll(String entryId, String buyerId, String token, String key, Instant requestedAt) {
        var candidate = new Candidate(entryId, buyerId, token, key);
        Instant receivedAt = clock.instant();
        boolean validTime = Duration.between(requestedAt, receivedAt).abs().compareTo(requestTolerance) <= 0;
        Instant expiry = validTime ? QueueExpiry.startingAt(receivedAt).value() : null;
        return store.heartbeat(candidate, requestedAt, receivedAt, expiry)
                .flatMap(result -> prepare(candidate, result))
                .flatMap(result -> {
                    boolean claimed = "CLAIMED".equals(result.code());
                    if (claimed || "RECOVER".equals(result.code())) {
                        return recovery.recover(entryId, claimed)
                                .then(Mono.defer(() -> store.finishPoll(candidate, clock.instant())));
                    }
                    return Mono.just(result);
                });
    }

    private Mono<Result> prepare(Candidate candidate, Result result) {
        if ("HEARTBEAT".equals(result.code())) {
            String screeningId = result.entry().screeningId();
            return result.windowEligible()
                    ? entryWindow.submit(screeningId, candidate,
                            candidates -> store.prepareBatch(screeningId, candidates, clock.instant()),
                            () -> store.prepare(candidate, clock.instant()))
                    : store.prepare(candidate, clock.instant());
        }
        return Mono.just(result);
    }

    public Mono<Result> withdraw(String entryId, String buyerId, String token) {
        return store.withdraw(entryId, buyerId, token, clock.instant()).flatMap(result -> {
            if (!"RECOVER".equals(result.code())) {
                return Mono.just(result);
            }
            return recovery.recover(entryId, false).flatMap(resolved ->
                    get(entryId, buyerId, token).map(current -> {
                        if (!resolved && "OK".equals(current.code()) && !"ENDED".equals(current.entry().status())) {
                            return new Result("PENDING", current.entry(), null, false);
                        }
                        return current;
                    }));
        });
    }
}
