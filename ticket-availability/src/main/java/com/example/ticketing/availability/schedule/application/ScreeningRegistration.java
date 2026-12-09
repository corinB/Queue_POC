package com.example.ticketing.availability.schedule.application;

import java.time.Instant;
import java.util.Objects;

import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningTimes;
import com.example.ticketing.availability.schedule.domain.vo.TotalAllocation;

public record ScreeningRegistration(String eventId, String screeningId, Instant opensAt,
                                    Instant closesAt, Instant startsAt, int totalAllocation,
                                    Instant occurredAt) {
    public ScreeningRegistration {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId is required");
        }
        Objects.requireNonNull(occurredAt, "occurredAt");
    }

    public Screening toScreening() {
        return Screening.register(new ScreeningId(screeningId), times(),
                new TotalAllocation(totalAllocation), occurredAt);
    }

    public boolean matches(Screening screening) {
        return screening.id().equals(new ScreeningId(screeningId))
                && screening.checkRegistration(screening.id(), times(), new TotalAllocation(totalAllocation))
                == Screening.RegistrationMatch.SAME;
    }

    private ScreeningTimes times() {
        return new ScreeningTimes(opensAt, closesAt, startsAt);
    }
}
