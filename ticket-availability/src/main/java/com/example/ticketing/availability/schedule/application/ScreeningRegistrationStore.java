package com.example.ticketing.availability.schedule.application;

import java.util.List;

import com.example.ticketing.availability.schedule.domain.model.Screening;

public interface ScreeningRegistrationStore {
    Opening record(ScreeningRegistration registration, int capacity, int waitingLimit);

    void complete(String eventId, String screeningId, Runnable initializeRuntime);

    boolean wasOpened(String screeningId);

    List<PendingOpening> pending(int limit);

    int capacity(String screeningId);

    boolean hasScheduleConflict(String screeningId);

    record PendingOpening(String eventId, Opening opening) {
    }

    record Opening(Screening screening, int capacity, int waitingLimit, boolean conflict) {
    }
}
