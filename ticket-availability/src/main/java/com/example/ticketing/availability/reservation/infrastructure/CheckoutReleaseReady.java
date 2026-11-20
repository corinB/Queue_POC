package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;

record CheckoutReleaseReady(String eventId, String eventType, int schemaVersion, String entryId, String screeningId,
                            String buyerId, String reservationId, String orderId, String outcome, String occurredAt) {
    static CheckoutReleaseReady from(CheckoutReleaseWork work) {
        return new CheckoutReleaseReady(work.eventId(), "CheckoutReleaseReady", 1, work.entryId(), work.screeningId(),
                work.buyerId(), work.reservationId(), work.orderId(), work.outcome().name(), work.occurredAt().toString());
    }
}
