package com.example.ticketing.availability.admission.application;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueueEntryView(String entryId, String screeningId, long queueNumber, Instant observedAt,
                             String status, Long position, Instant lastRenewedAt, Instant queueExpiresAt,
                             String reservationId, Instant admittedAt, Instant purchaseDeadline, String reason) {
}
