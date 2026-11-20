package com.example.ticketing.booking.admission.infrastructure;

import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Hint;
import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Result;
import com.example.ticketing.booking.admission.application.CheckoutReleaseWorker;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

@Component
@ConditionalOnProperty(name = "booking.checkout-release.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class CheckoutReleaseListener {
    private static final Logger LOG = LoggerFactory.getLogger(CheckoutReleaseListener.class);
    private static final Set<String> OUTCOMES = Set.of("SOLD", "DECLINED", "EXPIRED", "ABANDONED");
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);

    private final ObjectMapper json;
    private final CheckoutReleaseWorker worker;

    public CheckoutReleaseListener(ObjectMapper json, CheckoutReleaseWorker worker) {
        this.json = json;
        this.worker = worker;
    }

    @KafkaListener(topics = "checkout.release-ready.v1", groupId = "booking.checkout-release-ready.v1")
    public void consume(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        try {
            if (receive(record) == Result.RETRY) {
                acknowledgment.nack(RETRY_DELAY);
                return;
            }
        } catch (DataAccessException unavailable) {
            LOG.warn("Redis 정원 반환 확인이 지연됐습니다. partition={}, offset={}",
                    record.partition(), record.offset(), unavailable);
            acknowledgment.nack(RETRY_DELAY);
            return;
        }
        acknowledgment.acknowledge();
    }

    private Result receive(ConsumerRecord<String, String> record) {
        ReleaseReady notice;
        try {
            notice = record.value() == null ? null : json.readValue(record.value(), ReleaseReady.class);
        } catch (JacksonException invalid) {
            notice = null;
        }
        if (notice == null || !notice.valid(record.key())) {
            LOG.warn("유효하지 않은 정원 반환 알림입니다. partition={}, offset={}", record.partition(), record.offset());
            return Result.CONFLICT;
        }
        return worker.apply(notice.entryId(), new Hint(notice.screeningId(), notice.buyerId(), notice.reservationId(),
                notice.orderId(), notice.outcome()));
    }

    private record ReleaseReady(String eventId, String eventType, int schemaVersion, Instant occurredAt,
                                String entryId, String screeningId, String buyerId, String reservationId,
                                String orderId, String outcome) {
        boolean valid(String key) {
            return "CheckoutReleaseReady".equals(eventType) && schemaVersion == 1 && occurredAt != null
                    && present(eventId) && present(entryId) && entryId.equals(key) && present(screeningId)
                    && present(buyerId) && present(reservationId) && (orderId == null || present(orderId))
                    && outcome != null && OUTCOMES.contains(outcome);
        }

        private static boolean present(String value) {
            return value != null && !value.isBlank();
        }
    }
}
