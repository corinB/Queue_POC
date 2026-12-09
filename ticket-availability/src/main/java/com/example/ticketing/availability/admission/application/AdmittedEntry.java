package com.example.ticketing.availability.admission.application;

import java.time.Instant;

public record AdmittedEntry(String entryId, String buyerId, String screeningId, String reservationId, String orderId,
                            Instant admittedAt, Instant screeningClosesAt, Instant purchaseDeadline) {
}
