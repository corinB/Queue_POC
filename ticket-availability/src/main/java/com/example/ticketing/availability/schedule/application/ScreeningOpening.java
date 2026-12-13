package com.example.ticketing.availability.schedule.application;

import com.example.ticketing.availability.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.availability.admission.domain.vo.WaitingLimit;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore.BookingReadiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class ScreeningOpening {
    private static final Logger LOG = LoggerFactory.getLogger(ScreeningOpening.class);
    private final ScreeningRegistrationStore store;
    private final ScreeningRuntime runtime;
    private final ApplicationEventPublisher events;
    private final int capacity;
    private final int waitingLimit;

    public ScreeningOpening(ScreeningRegistrationStore store, ScreeningRuntime runtime,
                            ApplicationEventPublisher events,
                            @Value("${ticketing.admission.checkout-capacity:10}") int capacity,
                            @Value("${ticketing.admission.waiting-limit:10000}") int waitingLimit) {
        this.store = store;
        this.runtime = runtime;
        this.events = events;
        this.capacity = new CheckoutCapacity(capacity).value();
        this.waitingLimit = new WaitingLimit(waitingLimit).value();
    }

    public void accept(ScreeningRegistration registration) {
        ScreeningRegistrationStore.Opening opening = store.record(registration, capacity, waitingLimit);
        if (opening.conflict()) {
            return;
        }
        complete(registration.eventId(), opening);
    }

    @Scheduled(fixedDelay = 5000)
    public void recoverPending() {
        for (var pending : store.pending(100)) {
            try {
                complete(pending.eventId(), pending.opening());
            } catch (DataAccessException unavailable) {
                LOG.warn("Screening opening still pending: {}", pending.opening().screening().id().value(),
                        unavailable);
            }
        }
    }

    private void complete(String eventId, ScreeningRegistrationStore.Opening opening) {
        var screening = opening.screening();
        String screeningId = screening.id().value();
        store.complete(eventId, screeningId,
                () -> runtime.initialize(screening, opening.capacity(), opening.waitingLimit()));
        events.publishEvent(new BookingReadiness(screeningId, screening.totalAllocation().value(),
                screening.times().closesAt()));
    }
}
