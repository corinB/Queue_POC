package com.example.ticketing.availability.schedule.domain.model;

import java.time.Instant;
import java.util.Objects;

import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningTimes;
import com.example.ticketing.availability.schedule.domain.vo.TotalAllocation;

public final class Screening {
    private final ScreeningId id;
    private final ScreeningTimes times;
    private final TotalAllocation totalAllocation;
    private final Instant registeredAt;

    private Screening(ScreeningId id, ScreeningTimes times, TotalAllocation totalAllocation, Instant registeredAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.times = Objects.requireNonNull(times, "times");
        this.totalAllocation = Objects.requireNonNull(totalAllocation, "totalAllocation");
        this.registeredAt = Objects.requireNonNull(registeredAt, "registeredAt");
    }

    public static Screening register(ScreeningId id, ScreeningTimes times,
                                     TotalAllocation totalAllocation, Instant registeredAt) {
        return new Screening(id, times, totalAllocation, registeredAt);
    }

    public ScreeningId id() {
        return id;
    }

    public ScreeningTimes times() {
        return times;
    }

    public TotalAllocation totalAllocation() {
        return totalAllocation;
    }

    public Instant registeredAt() {
        return registeredAt;
    }

    public RegistrationMatch checkRegistration(ScreeningId id, ScreeningTimes times, TotalAllocation totalAllocation) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(times, "times");
        Objects.requireNonNull(totalAllocation, "totalAllocation");

        if (!this.id.equals(id)) {
            throw new IllegalArgumentException("Cannot compare registrations for different screenings");
        }
        if (this.times.equals(times) && this.totalAllocation.equals(totalAllocation)) {
            return RegistrationMatch.SAME;
        }
        return RegistrationMatch.CONFLICT;
    }

    public boolean acceptsEntryAt(Instant now) {
        Objects.requireNonNull(now, "now");
        return !now.isBefore(times.opensAt()) && now.isBefore(times.closesAt());
    }

    public enum RegistrationMatch {
        SAME,
        CONFLICT
    }
}
