package com.example.ticketing.availability.schedule.application;

import java.time.Clock;

import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore.BookingReadiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
public class BookingReadinessPublication {
    private static final Logger LOG = LoggerFactory.getLogger(BookingReadinessPublication.class);
    private static final int BATCH_SIZE = 100;
    private final ScreeningRegistrationStore store;
    private final ScreeningRuntime runtime;
    private final Clock clock;
    private BookingReadiness cursor;

    public BookingReadinessPublication(ScreeningRegistrationStore store, ScreeningRuntime runtime, Clock clock) {
        this.store = store;
        this.runtime = runtime;
        this.clock = clock;
    }

    // Without an outer transaction, ScreeningRegistrationStore.complete has already committed.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void publishAfterCommit(BookingReadiness readiness) {
        publish(readiness);
    }

    @Scheduled(fixedDelayString = "${ticketing.admission.readiness-publication-delay-ms:5000}")
    public void publishPending() {
        var batch = store.pendingBookingReadiness(clock.instant(), cursor, BATCH_SIZE);
        for (BookingReadiness readiness : batch) {
            if (!publish(readiness)) {
                // Limit a failed pass to one dependency timeout and advance so other rows can be retried.
                cursor = readiness;
                return;
            }
        }
        cursor = batch.size() == BATCH_SIZE ? batch.getLast() : null;
    }

    private boolean publish(BookingReadiness readiness) {
        try {
            runtime.publishBookingReadiness(readiness.screeningId(), readiness.totalQuantity());
            store.markBookingReadinessPublished(readiness.screeningId());
            return true;
        } catch (RuntimeException unavailable) {
            LOG.warn("Booking readiness publication pending for screening {}", readiness.screeningId(), unavailable);
            return false;
        }
    }
}
