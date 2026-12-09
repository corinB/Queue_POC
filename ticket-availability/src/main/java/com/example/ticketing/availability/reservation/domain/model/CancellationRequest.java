package com.example.ticketing.availability.reservation.domain.model;

import java.time.Instant;

public record CancellationRequest(String requestId, String refundId, Instant requestedAt, Status status) {
    CancellationRequest withStatus(Status status) {
        return new CancellationRequest(requestId, refundId, requestedAt, status);
    }

    public enum Status {
        REQUESTED, REFUND_PENDING, DECLINED, APPROVED
    }
}
