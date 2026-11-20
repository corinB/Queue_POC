package com.example.ticketing.booking.admission.application;

import java.time.Instant;
import java.util.List;

public interface CheckoutReleaseStore {
    List<String> pending(long offset, int limit);

    Result apply(String entryId, Hint hint, Instant now);

    record Hint(String screeningId, String buyerId, String reservationId, String orderId, String outcome) {
    }

    enum Result {
        RELEASED, ALREADY_RELEASED, RETRY, CONFLICT
    }
}
