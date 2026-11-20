package com.example.ticketing.booking.schedule.infrastructure;

import java.time.Instant;
import java.util.Objects;
import com.example.ticketing.booking.admission.application.AdmissionStore;
import com.example.ticketing.booking.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.booking.admission.domain.vo.WaitingLimit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ScreeningScheduleListener {
    private static final Logger LOG = LoggerFactory.getLogger(ScreeningScheduleListener.class);

    private final ObjectMapper json;
    private final AdmissionStore store;
    private final int capacity;
    private final int waitingLimit;

    public ScreeningScheduleListener(ObjectMapper json, AdmissionStore store,
                                     @Value("${ticketing.admission.checkout-capacity:10}") int capacity,
                                     @Value("${ticketing.admission.waiting-limit:10000}") int waitingLimit) {
        this.json = json;
        this.store = store;
        this.capacity = new CheckoutCapacity(capacity).value();
        this.waitingLimit = new WaitingLimit(waitingLimit).value();
    }

    @KafkaListener(topics = "screenings.v1", groupId = "booking.screenings.v1")
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        Schedule message = json.readValue(record.value(), Schedule.class);
        if (!"ScreeningScheduled".equals(message.eventType()) || message.schemaVersion() != 1
                || !Objects.equals(record.key(), message.screeningId()) || blank(message.screeningId())
                || blank(message.eventId()) || message.occurredAt() == null || message.opensAt() == null
                || message.closesAt() == null || message.startsAt() == null
                || !message.opensAt().isBefore(message.closesAt())
                || !message.closesAt().isBefore(message.startsAt()) || message.totalAllocation() < 1) {
            throw new IllegalArgumentException("Unexpected screening schedule envelope");
        }
        String result = store.register(new AdmissionStore.Schedule(message.eventId(), message.screeningId(),
                message.opensAt(), message.closesAt(), message.startsAt(), message.totalAllocation(), capacity,
                waitingLimit));
        if ("CONFLICT".equals(result)) {
            LOG.warn("Ignored conflicting screening schedule for {}", message.screeningId());
        } else if (!"OK".equals(result)) {
            throw new IllegalStateException("Schedule registration not confirmed: " + result);
        }
        acknowledgment.acknowledge();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private record Schedule(String eventId, String eventType, int schemaVersion, Instant occurredAt,
                            String screeningId, Instant opensAt, Instant closesAt, Instant startsAt,
                            int totalAllocation) {
    }
}
