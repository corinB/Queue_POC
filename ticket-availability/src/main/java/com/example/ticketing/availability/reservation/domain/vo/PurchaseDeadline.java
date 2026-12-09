package com.example.ticketing.availability.reservation.domain.vo;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

public record PurchaseDeadline(Instant value) {
    private static final Duration PURCHASE_WINDOW = Duration.ofMinutes(5);

    public PurchaseDeadline {
        Objects.requireNonNull(value, "구매 기한은 필수입니다");
    }

    public static PurchaseDeadline fromAdmission(Instant admittedAt, Instant screeningClosesAt) {
        Objects.requireNonNull(admittedAt, "최초 입장 시각은 필수입니다");
        Objects.requireNonNull(screeningClosesAt, "회차 마감 시각은 필수입니다");
        if (!admittedAt.isBefore(screeningClosesAt)) {
            throw new IllegalArgumentException("최초 입장 시각은 회차 마감 전이어야 합니다");
        }

        if (Duration.between(admittedAt, screeningClosesAt).compareTo(PURCHASE_WINDOW) <= 0) {
            return new PurchaseDeadline(screeningClosesAt);
        }
        return new PurchaseDeadline(admittedAt.plus(PURCHASE_WINDOW));
    }

    public boolean hasElapsedAt(Instant now) {
        return !now.isBefore(value);
    }
}
