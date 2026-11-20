package com.example.ticketing.availability.reservation.application;

import java.time.Instant;

public record CheckoutReleaseWork(String entryId, String screeningId, String buyerId, String reservationId,
                                  String orderId, Outcome outcome, Instant occurredAt, String eventId) {
    public enum Outcome {
        SOLD, DECLINED, EXPIRED, ABANDONED
    }
}
