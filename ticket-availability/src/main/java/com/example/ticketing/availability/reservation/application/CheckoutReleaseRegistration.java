package com.example.ticketing.availability.reservation.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
public class CheckoutReleaseRegistration {
    private static final Logger LOG = LoggerFactory.getLogger(CheckoutReleaseRegistration.class);
    private static final int BATCH_SIZE = 100;

    private final CheckoutReleaseWorkStore store;
    private final CheckoutReleaseProjection projection;
    private final Clock clock;
    private final Optional<CheckoutReleaseNotifier> notifier;
    private CheckoutReleaseWork after;

    public CheckoutReleaseRegistration(CheckoutReleaseWorkStore store, CheckoutReleaseProjection projection, Clock clock,
                                       Optional<CheckoutReleaseNotifier> notifier) {
        this.store = store;
        this.projection = projection;
        this.clock = clock;
        this.notifier = notifier;
    }

    @Scheduled(fixedDelayString = "${ticketing.checkout-release.registration-delay-ms:1000}")
    public void runOnce() {
        var batch = store.pending(after, BATCH_SIZE);
        for (CheckoutReleaseWork work : batch) {
            try {
                register(work);
            } catch (RuntimeException failure) {
                LOG.warn("Checkout release registration failed for entry {} and event {}", work.entryId(), work.eventId(), failure);
            }
        }
        // Rotate even when an older item failed, then revisit it on the next pass.
        after = batch.size() == BATCH_SIZE ? batch.getLast() : null;
    }

    public void register(CheckoutReleaseWork work) {
        if (!projection.register(work)) {
            throw new IllegalStateException("다른 정원 반환 작업이 이미 같은 신청에 등록되어 있습니다");
        }
        store.markRegistered(work, clock.instant());
        try {
            notifier.ifPresent(publisher -> publisher.notifyReady(work));
        } catch (RuntimeException failure) {
            LOG.warn("Checkout release notification could not be submitted for entry {}", work.entryId(), failure);
        }
    }
}
