package com.example.ticketing.booking.admission.application;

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

    Result join(String entryId, String token, String buyerId, String screeningId, String key, Instant now,
                Instant expiresAt, boolean ready);

    Result get(String entryId, String buyerId, String token, Instant now);

    Result heartbeat(Candidate candidate, Instant requestedAt, Instant now, Instant expiresAt);

    Result prepare(Candidate candidate, Instant now);

    List<Result> prepareBatch(String screeningId, List<Candidate> candidates, Instant now);

    Result finishPoll(Candidate candidate, Instant now);

    Result withdraw(String entryId, String buyerId, String token, Instant now);

    List<String> due(Instant now, int limit);

    Optional<Work> work(String entryId, Instant now);

    Optional<Work> requestConfirmation(String entryId, Instant now);

    boolean confirmed(Work work, String reservationId, Instant admittedAt, Instant deadline, Instant now);

    boolean closed(Work work, Instant now);

    void cancellationHandedOff(Work work, Instant now);

    void retry(Work work, Instant retryAt);
}
