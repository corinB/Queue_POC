package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseNotifier;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaCheckoutReleaseNotifierTest {
    private static final String TOPIC = "checkout.release-ready.v1";
    private static final CheckoutReleaseWork WORK = new CheckoutReleaseWork(UUID.randomUUID().toString(), "screening",
            "buyer", "reservation", "order", CheckoutReleaseWork.Outcome.SOLD, Instant.parse("2026-12-10T10:02:03Z"), "event");

    @Test
    @DisplayName("split 기본값과 알림을 요청한 legacy 모두 브로커 없이 실행한다")
    void enablesOnlyExplicitSplitNotification() {
        try (var split = context(Map.of("ticketing.admission.mode", "split"), false);
             var legacy = context(Map.of("ticketing.admission.mode", "legacy",
                     "ticketing.checkout-release.notify-enabled", "true"), false)) {
            assertTrue(split.getBeansOfType(CheckoutReleaseNotifier.class).isEmpty());
            assertTrue(legacy.getBeansOfType(CheckoutReleaseNotifier.class).isEmpty());
        }
    }

    @Test
    @DisplayName("브로커가 응답하지 않아도 등록 호출이 끝나고 다음 알림을 보낼 수 있다")
    void brokerWaitAndLostAckDoNotBlockCaller() throws Exception {
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var producerFactory = new DefaultKafkaProducerFactory<Object, Object>(Map.of());
        var template = new KafkaTemplate<Object, Object>(producerFactory) {
            @Override
            public CompletableFuture<SendResult<Object, Object>> send(String topic, Object key, Object data) {
                if (calls.incrementAndGet() == 1) {
                    firstEntered.countDown();
                    try {
                        releaseFirst.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return CompletableFuture.failedFuture(new IllegalStateException("broker acknowledgment unavailable"));
                }
                secondEntered.countDown();
                return CompletableFuture.completedFuture(null);
            }
        };
        var notifier = new KafkaCheckoutReleaseNotifier(template, new ObjectMapper());
        try {
            CompletableFuture.runAsync(() -> notifier.notifyReady(WORK)).get(2, TimeUnit.SECONDS);
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> notifier.notifyReady(WORK)).get(2, TimeUnit.SECONDS);
            releaseFirst.countDown();
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
        } finally {
            releaseFirst.countDown();
            notifier.close();
            producerFactory.destroy();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TICKETING_RELEASE_TEST_KAFKA", matches = ".+")
    @DisplayName("같은 반환 작업의 반복 알림은 실제 Kafka에 같은 키와 본문으로 도착한다")
    void publishesSameImmutableMessageToKafka() {
        String bootstrap = System.getenv("TICKETING_RELEASE_TEST_KAFKA");
        var properties = Map.<String, Object>of("ticketing.admission.mode", "split",
                "ticketing.checkout-release.notify-enabled", "true", "spring.kafka.bootstrap-servers", bootstrap);
        var consumerProperties = Map.<String, Object>of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG, "test-checkout-release-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest", ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        try (var app = context(properties, true);
             var consumer = new KafkaConsumer<>(consumerProperties, new StringDeserializer(), new StringDeserializer())) {
            var notifier = app.getBean(CheckoutReleaseNotifier.class);
            consumer.subscribe(List.of(TOPIC));
            notifier.notifyReady(WORK);
            notifier.notifyReady(WORK);
            var records = new ArrayList<ConsumerRecord<String, String>>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (records.size() < 2 && System.nanoTime() < deadline) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    if (WORK.entryId().equals(record.key())) {
                        records.add(record);
                    }
                }
            }
            assertEquals(2, records.size());
            assertEquals(records.getFirst().value(), records.getLast().value());
            var payload = new ObjectMapper().readTree(records.getFirst().value());
            assertEquals("CheckoutReleaseReady", payload.path("eventType").asText());
            assertEquals(1, payload.path("schemaVersion").asInt());
            assertEquals(WORK.eventId(), payload.path("eventId").asText());
            assertEquals(WORK.entryId(), payload.path("entryId").asText());
            assertEquals(WORK.reservationId(), payload.path("reservationId").asText());
            assertEquals(WORK.occurredAt().toString(), payload.path("occurredAt").asText());
        }
    }

    private AnnotationConfigApplicationContext context(Map<String, Object> properties, boolean kafka) {
        var app = new AnnotationConfigApplicationContext();
        app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        app.register(KafkaCheckoutReleaseNotifier.class);
        if (kafka) {
            app.register(KafkaAutoConfiguration.class);
            app.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        }
        app.refresh();
        return app;
    }
}
