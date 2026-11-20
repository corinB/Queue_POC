package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseNotifier;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
@ConditionalOnProperty(name = "ticketing.checkout-release.notify-enabled", havingValue = "true")
class KafkaCheckoutReleaseNotifier implements CheckoutReleaseNotifier {
    private static final Logger LOG = LoggerFactory.getLogger(KafkaCheckoutReleaseNotifier.class);
    private static final String TOPIC = "checkout.release-ready.v1";

    private final KafkaTemplate<Object, Object> kafka;
    private final ObjectMapper json;
    // Producer metadata lookup can block; neither it nor broker acknowledgments run on the registration thread.
    private final ThreadPoolExecutor sends = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100), Thread.ofPlatform().daemon().name("checkout-release-notify").factory());

    KafkaCheckoutReleaseNotifier(KafkaTemplate<Object, Object> kafka, ObjectMapper json) {
        this.kafka = kafka;
        this.json = json;
    }

    @Override
    public void notifyReady(CheckoutReleaseWork work) {
        sends.execute(() -> send(work));
    }

    private void send(CheckoutReleaseWork work) {
        try {
            String message = json.writeValueAsString(CheckoutReleaseReady.from(work));
            kafka.send(TOPIC, work.entryId(), message).whenComplete((result, failure) -> {
                if (failure != null) {
                    LOG.warn("Checkout release notification failed for entry {}", work.entryId(), failure);
                }
            });
        } catch (RuntimeException failure) {
            LOG.warn("Checkout release notification failed for entry {}", work.entryId(), failure);
        }
    }

    @PreDestroy
    void close() {
        sends.shutdownNow();
    }
}
