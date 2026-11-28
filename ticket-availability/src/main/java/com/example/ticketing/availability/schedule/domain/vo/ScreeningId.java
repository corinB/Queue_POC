package com.example.ticketing.availability.schedule.domain.vo;

import java.util.Objects;

public record ScreeningId(String value) {
    public ScreeningId {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("Screening ID must not be blank");
        }
    }
}
