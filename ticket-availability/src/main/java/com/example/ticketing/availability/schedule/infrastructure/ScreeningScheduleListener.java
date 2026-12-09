package com.example.ticketing.availability.schedule.infrastructure;

import java.time.Instant;

import com.example.ticketing.availability.schedule.application.ScreeningOpening;
import com.example.ticketing.availability.schedule.application.ScreeningRegistration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ScreeningScheduleListener {
    private final ObjectMapper json;
    private final ScreeningOpening opening;

    public ScreeningScheduleListener(ObjectMapper json, ScreeningOpening opening) {
        this.json = json;
        this.opening = opening;
    }

    @KafkaListener(topics = "screenings.v1", groupId = "ticket-availability.screenings.v1")
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        Schedule message = json.readValue(record.value(), Schedule.class);
        if (!"ScreeningScheduled".equals(message.eventType()) || message.schemaVersion() != 1
                || !java.util.Objects.equals(record.key(), message.screeningId())) {
            throw new IllegalArgumentException("Unexpected screening schedule envelope");
        }
        opening.accept(new ScreeningRegistration(message.eventId(), message.screeningId(), message.opensAt(),
                message.closesAt(), message.startsAt(), message.totalAllocation(), message.occurredAt()));
        acknowledgment.acknowledge();
    }

    private record Schedule(String eventId, String eventType, int schemaVersion, Instant occurredAt,
                            String screeningId, Instant opensAt, Instant closesAt, Instant startsAt,
                            int totalAllocation) {
    }
}
