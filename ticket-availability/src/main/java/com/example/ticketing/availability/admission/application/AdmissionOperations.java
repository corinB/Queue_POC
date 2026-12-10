package com.example.ticketing.availability.admission.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AdmissionOperations {
    record Result(String code, QueueEntryView entry, String token, boolean windowEligible) {
        public Result(String code, QueueEntryView entry, String token) {
            this(code, entry, token, false);
        }
    }

    record EntryCandidate(String entryId, String buyerId, String token, String idempotencyKey,
                          String reservationId, String orderId) {
    }

    Result join(String entryId, String token, String buyerId, String screeningId, String idempotencyKey,
                Instant now, Instant expiresAt);

    Result get(String entryId, String buyerId, String token, Instant now);

    Result heartbeat(String entryId, String buyerId, String token, String idempotencyKey, Instant requestedAt,
                     Instant now, Instant expiresAt);

    Optional<Instant> closesAt(String screeningId);

    Result admit(String entryId, String buyerId, String token, String idempotencyKey, String reservationId,
                 String orderId, Instant now, Instant purchaseDeadline);

    List<Result> admitBatch(String screeningId, List<EntryCandidate> candidates, Instant now, Instant purchaseDeadline);

    Result withdraw(String entryId, String buyerId, String token, Instant now);
}
