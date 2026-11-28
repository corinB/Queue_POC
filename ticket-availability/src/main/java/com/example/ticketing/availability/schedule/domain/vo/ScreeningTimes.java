package com.example.ticketing.availability.schedule.domain.vo;

import java.time.Instant;
import java.util.Objects;

public record ScreeningTimes(Instant opensAt, Instant closesAt, Instant startsAt) {
    public ScreeningTimes {
        Objects.requireNonNull(opensAt, "opensAt");
        Objects.requireNonNull(closesAt, "closesAt");
        Objects.requireNonNull(startsAt, "startsAt");

        if (!opensAt.isBefore(closesAt) || !closesAt.isBefore(startsAt)) {
            throw new IllegalArgumentException("Screening times must follow opening, closing, and start order");
        }
    }
}
