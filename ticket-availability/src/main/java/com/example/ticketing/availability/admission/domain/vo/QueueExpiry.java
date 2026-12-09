package com.example.ticketing.availability.admission.domain.vo;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

public record QueueExpiry(Instant value) {
    private static final Duration WAITING_TTL = Duration.ofSeconds(30);

    public QueueExpiry {
        Objects.requireNonNull(value, "대기 만료 시각은 필수입니다");
    }

    public static QueueExpiry startingAt(Instant serverTime) {
        return new QueueExpiry(serverTime.plus(WAITING_TTL));
    }

    public boolean hasExpiredAt(Instant serverTime) {
        return !serverTime.isBefore(value);
    }
}
