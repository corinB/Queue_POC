package com.example.ticketing.booking.admission.application;

import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AdmissionStore {
    record Candidate(String entryId, String buyerId, String token, String key) {
    }

    record Entry(String entryId, String screeningId, long queueNumber, Instant observedAt, String status,
                 Long position, Instant lastRenewedAt, Instant queueExpiresAt, String reservationId,
                 Instant admittedAt, Instant purchaseDeadline, String reason) {
    }

    record Result(String code, Entry entry, String token, boolean windowEligible) {
    }

    record Work(String entryId, String screeningId, String buyerId, String status, Instant admittedAt,
                String reservationId, boolean cancelRequested) {
    }

    record Schedule(String eventId, String screeningId, Instant opensAt, Instant closesAt, Instant startsAt,
                    int totalQuantity, int capacity, int waitingLimit) {
    }

    String register(Schedule schedule);

    Mono<Result> join(String entryId, String token, String buyerId, String screeningId, String key, Instant now,
                      Instant expiresAt);

    Mono<Result> get(String entryId, String buyerId, String token, Instant now);

    Mono<Result> heartbeat(Candidate candidate, Instant requestedAt, Instant now, Instant expiresAt);

    Mono<Result> prepare(Candidate candidate, Instant now);

    Mono<List<Result>> prepareBatch(String screeningId, List<Candidate> candidates, Instant now);

    Mono<Result> finishPoll(Candidate candidate, Instant now);

    Mono<Result> withdraw(String entryId, String buyerId, String token, Instant now);

    List<String> due(Instant now, int limit);

    Mono<Optional<Work>> work(String entryId, Instant now);

    Mono<Optional<Work>> requestConfirmation(String entryId, Instant now);

    Mono<Boolean> confirmed(Work work, String reservationId, Instant admittedAt, Instant deadline, Instant now);

    Mono<Boolean> closed(Work work, Instant now);

    Mono<Void> cancellationHandedOff(Work work, Instant now);

    Mono<Void> retry(Work work, Instant retryAt);
}
