package com.example.ticketing.availability.schedule.application;

import com.example.ticketing.availability.schedule.domain.model.Screening;

public interface ScreeningRuntime {
    void initialize(Screening screening, int capacity, int waitingLimit);

    void publishBookingReadiness(String screeningId, int totalQuantity);

    boolean ready(String screeningId);

    int payingCount(String screeningId);
}
