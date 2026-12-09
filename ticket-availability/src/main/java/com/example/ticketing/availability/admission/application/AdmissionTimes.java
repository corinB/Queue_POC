package com.example.ticketing.availability.admission.application;

import java.time.Duration;
import java.time.Instant;

import com.example.ticketing.availability.reservation.domain.vo.PurchaseDeadline;

final class AdmissionTimes {
    private AdmissionTimes() {
    }

    static boolean validRequestTime(Instant requestedAt, Instant receivedAt, Duration tolerance) {
        return requestedAt != null && Duration.between(requestedAt, receivedAt).abs().compareTo(tolerance) <= 0;
    }

    static Instant purchaseDeadline(Instant admittedAt, Instant closesAt) {
        return PurchaseDeadline.fromAdmission(admittedAt, closesAt).value();
    }
}
