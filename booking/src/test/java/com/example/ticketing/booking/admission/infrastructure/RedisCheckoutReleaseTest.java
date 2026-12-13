package com.example.ticketing.booking.admission.infrastructure;

import com.example.ticketing.booking.BookingApplication;
import com.example.ticketing.booking.admission.application.AdmissionStore;
import com.example.ticketing.booking.admission.application.AdmissionStore.Candidate;
import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Hint;
import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Result;
import com.example.ticketing.booking.admission.application.CheckoutReleaseWorker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.support.Acknowledgment;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_STAGE3_REDIS_PORT", matches = "[0-9]+")
class RedisCheckoutReleaseTest {
    private static final String WORK = "booking:checkout-release:work:";
    private static final String PENDING = "booking:checkout-release:pending";
    private static final String APPLIED = "booking:checkout-release:applied:";
    private static final String PREPARATION_DUE = "booking:preparation:due";
    private static final Instant NOW = Instant.parse("2026-12-10T09:40:00Z");

    @Test
    @DisplayName("Kafka를 끈 booking이 Redis 목록의 확정 구매 한 건을 발견해 한 자리를 반환한다")
    void pollingReleasesSoldCheckoutWithoutKafka() throws InterruptedException {
        try (var app = new SpringApplicationBuilder(BookingApplication.class).web(WebApplicationType.NONE).run(
                "--booking.checkout-release.kafka.enabled=false", "--spring.kafka.listener.auto-startup=false",
                "--ticket.admission.recovery-delay-ms=600000",
                "--spring.data.redis.port=" + System.getenv("TICKETING_STAGE3_REDIS_PORT"))) {
            var redis = app.getBean(StringRedisTemplate.class);
            var store = app.getBean(AdmissionStore.class);
            var checkout = openCheckout(store, redis);
            confirm(store, checkout);
            assertEquals("1", count(redis, checkout));

            registerWork(redis, checkout, "SOLD");
            awaitRelease(redis, checkout);

            assertEquals("0", count(redis, checkout));
            assertEquals("ENDED",
                    await(store.get(checkout.entry(), checkout.buyer(), checkout.token(), NOW)).entry().status());
            assertEquals("PURCHASE_ENDED",
                    await(store.get(checkout.entry(), checkout.buyer(), checkout.token(), NOW)).entry().reason());
            assertNull(redis.opsForValue().get("booking:buyer:" + checkout.buyer()));
            assertNull(redis.opsForZSet().score(PENDING, checkout.entry()));
            assertTrue(redis.hasKey(WORK + checkout.entry()));
            assertTrue(redis.hasKey(APPLIED + checkout.entry()));
        }
    }

    @Test
    @DisplayName("알림과 폴링이 경합해도 정원을 한 번 반환하고 다른 이벤트 ID의 재전달은 새 신청을 보존한다")
    void racingTriggersAndLateReplayKeepNewOwner() throws Exception {
        try (var fixture = new RedisFixture()) {
            var checkout = openCheckout(fixture.admissions, fixture.redis);
            confirm(fixture.admissions, checkout);
            var poll = new Candidate(checkout.entry(), checkout.buyer(), checkout.token(), "poll");
            assertEquals("ADMITTED", await(fixture.admissions.finishPoll(poll, NOW)).entry().status());
            fixture.redis.opsForZSet().add(PREPARATION_DUE, checkout.entry(), NOW.toEpochMilli());
            registerWork(fixture.redis, checkout, "SOLD");
            var ack = new AtomicInteger();
            var begin = new CountDownLatch(1);
            try (var executors = Executors.newVirtualThreadPerTaskExecutor()) {
                var notification = executors.submit(() -> {
                    begin.await();
                    fixture.listener.consume(notice(checkout, "SOLD"), () -> {
                        assertTrue(fixture.redis.hasKey(APPLIED + checkout.entry()));
                        assertEquals("0", count(fixture.redis, checkout));
                        ack.incrementAndGet();
                    });
                    return null;
                });
                var scheduled = executors.submit(() -> {
                    begin.await();
                    fixture.worker.poll();
                    return null;
                });
                begin.countDown();
                notification.get(5, TimeUnit.SECONDS);
                scheduled.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, ack.get());
            assertNull(fixture.redis.opsForZSet().score(PENDING, checkout.entry()));
            assertNull(fixture.redis.opsForZSet().score(PREPARATION_DUE, checkout.entry()));
            assertEquals("ADMITTED",
                    await(fixture.admissions.heartbeat(poll, NOW, NOW, NOW.plusSeconds(30))).entry().status());
            String receipt = fixture.redis.opsForValue().get(APPLIED + checkout.entry());

            var next = new Checkout(checkout.screening(), id(), checkout.buyer(), id(), id());
            prepare(fixture.admissions, next);
            confirm(fixture.admissions, next);
            fixture.listener.consume(notice(checkout, "SOLD"), ack::incrementAndGet);

            assertEquals(2, ack.get());
            assertEquals(receipt, fixture.redis.opsForValue().get(APPLIED + checkout.entry()));
            assertEquals("1", count(fixture.redis, checkout));
            assertEquals(next.entry(), fixture.redis.opsForValue().get("booking:buyer:" + checkout.buyer()));
            assertEquals("ADMITTED",
                    await(fixture.admissions.get(next.entry(), next.buyer(), next.token(), NOW)).entry().status());
        }
    }

    @Test
    @DisplayName("반환 작업이 입장 반영보다 먼저 오면 재전달하며 입장 확인 뒤 원래 작업만 적용한다")
    void retriesUntilLocalAdmissionIsConfirmed() {
        try (var fixture = new RedisFixture()) {
            var checkout = openCheckout(fixture.admissions, fixture.redis);
            registerWork(fixture.redis, checkout, "ABANDONED");
            var ack = new AtomicInteger();
            var nack = new AtomicInteger();
            var acknowledgement = new Acknowledgment() {
                @Override
                public void acknowledge() {
                    ack.incrementAndGet();
                }

                @Override
                public void nack(Duration delay) {
                    nack.incrementAndGet();
                }
            };
            var announcement = notice(checkout, "ABANDONED");
            fixture.listener.consume(announcement, acknowledgement);

            assertEquals(1, nack.get());
            assertEquals(0, ack.get());
            assertEquals("1", count(fixture.redis, checkout));
            assertFalse(fixture.redis.hasKey(APPLIED + checkout.entry()));
            assertEquals((double) NOW.toEpochMilli(), fixture.redis.opsForZSet().score(PENDING, checkout.entry()));

            confirm(fixture.admissions, checkout);
            fixture.listener.consume(announcement, acknowledgement);
            assertEquals(1, nack.get());
            assertEquals(1, ack.get());
            assertEquals("0", count(fixture.redis, checkout));
        }
    }

    @Test
    @DisplayName("일치하지 않는 알림과 근거가 없거나 잘못된 Redis 작업에는 정원을 반환하지 않는다")
    void rejectsMismatchedOrMissingEvidence() {
        try (var fixture = new RedisFixture()) {
            var checkout = openCheckout(fixture.admissions, fixture.redis);
            confirm(fixture.admissions, checkout);
            assertEquals(Result.RETRY, fixture.worker.apply(checkout.entry(), null));
            registerWork(fixture.redis, checkout, "DECLINED");
            assertEquals(Result.CONFLICT, fixture.worker.apply(checkout.entry(),
                    new Hint(checkout.screening(), "other-buyer", checkout.reservation(), null, "DECLINED")));
            assertEquals(Result.CONFLICT, fixture.worker.apply(checkout.entry(),
                    new Hint(checkout.screening(), checkout.buyer(), "other-reservation", null, "DECLINED")));
            assertEquals(Result.CONFLICT, fixture.worker.apply(checkout.entry(),
                    new Hint("other-screening", checkout.buyer(), checkout.reservation(), null, "DECLINED")));
            assertEquals("1", count(fixture.redis, checkout));
            assertFalse(fixture.redis.hasKey(APPLIED + checkout.entry()));

            String state = "booking:screening:" + checkout.screening() + ":admission";
            fixture.redis.opsForHash().put(state, "checkoutCount", "0");
            assertEquals(Result.CONFLICT, fixture.worker.apply(checkout.entry(), null));
            assertEquals(checkout.entry(), fixture.redis.opsForValue().get("booking:buyer:" + checkout.buyer()));
            var entry = await(fixture.admissions.get(checkout.entry(), checkout.buyer(), checkout.token(), NOW)).entry();
            assertEquals("ADMITTED", entry.status());
            assertFalse(fixture.redis.hasKey(APPLIED + checkout.entry()));
            fixture.redis.opsForHash().put(state, "checkoutCount", "1");
            assertEquals(Result.RELEASED, fixture.worker.apply(checkout.entry(), null));
        }
    }

    @Test
    @DisplayName("앞 페이지의 잘못된 작업을 보존하면서 뒤 페이지의 정상 작업을 처리한다")
    void blockedFirstPageDoesNotHideLaterWork() {
        try (var fixture = new RedisFixture()) {
            var checkout = openCheckout(fixture.admissions, fixture.redis);
            confirm(fixture.admissions, checkout);
            var invalid = new ArrayList<String>();
            try {
                for (int index = 0; index < 32; index++) {
                    String entry = id();
                    invalid.add(entry);
                    fixture.redis.opsForValue().set(WORK + entry, "invalid JSON");
                    fixture.redis.opsForZSet().add(PENDING, entry, 0);
                }
                registerWork(fixture.redis, checkout, "EXPIRED");

                fixture.worker.poll();
                assertEquals("1", count(fixture.redis, checkout));
                fixture.worker.poll();

                assertEquals("0", count(fixture.redis, checkout));
                assertTrue(invalid.stream().allMatch(entry ->
                        fixture.redis.opsForZSet().score(PENDING, entry) != null
                                && !fixture.redis.hasKey(APPLIED + entry)));
            } finally {
                fixture.redis.opsForZSet().remove(PENDING, invalid.toArray());
                fixture.redis.delete(invalid.stream().map(entry -> WORK + entry).toList());
            }
        }
    }

    private static Checkout openCheckout(AdmissionStore store, StringRedisTemplate redis) {
        var checkout = new Checkout(id(), id(), id(), id(), id());
        assertEquals("OK", store.register(new AdmissionStore.Schedule(id(), checkout.screening(), NOW.minusSeconds(1),
                NOW.plusSeconds(600), NOW.plusSeconds(900), 10, 1, 10)));
        String ticket = "ticket:screening:" + checkout.screening();
        redis.opsForHash().putAll(ticket + ":stock", Map.of("total", "10", "available", "10", "held", "0"));
        redis.opsForValue().set(ticket + ":booking-ready", "10");
        prepare(store, checkout);
        return checkout;
    }

    private static void prepare(AdmissionStore store, Checkout checkout) {
        assertEquals("CREATED", await(store.join(checkout.entry(), checkout.token(), checkout.buyer(), checkout.screening(),
                "join-" + checkout.entry(), NOW, NOW.plusSeconds(30))).code());
        var candidate = new Candidate(checkout.entry(), checkout.buyer(), checkout.token(), "poll");
        assertEquals("HEARTBEAT", await(store.heartbeat(candidate, NOW, NOW, NOW.plusSeconds(30))).code());
        assertEquals("CLAIMED", await(store.prepare(candidate, NOW)).code());
    }

    private static void confirm(AdmissionStore store, Checkout checkout) {
        var requested = await(store.requestConfirmation(checkout.entry(), NOW)).orElseThrow();
        assertTrue(await(store.confirmed(requested, checkout.reservation(), NOW, NOW.plusSeconds(300), NOW)));
    }

    private static <T> T await(Mono<T> result) {
        return result.block(Duration.ofSeconds(5));
    }

    private static void registerWork(StringRedisTemplate redis, Checkout checkout, String outcome) {
        redis.opsForValue().set(WORK + checkout.entry(), workMessage(checkout, outcome));
        redis.opsForZSet().add(PENDING, checkout.entry(), NOW.toEpochMilli());
    }

    private static ConsumerRecord<String, String> notice(Checkout checkout, String outcome) {
        return new ConsumerRecord<>("checkout.release-ready.v1", 0, 0, checkout.entry(), workMessage(checkout, outcome));
    }

    private static String workMessage(Checkout checkout, String outcome) {
        return """
                {"eventId":"%s","eventType":"CheckoutReleaseReady","schemaVersion":1,"entryId":"%s",
                 "screeningId":"%s","buyerId":"%s","reservationId":"%s","orderId":"order",
                 "outcome":"%s","occurredAt":"%s"}
                """.formatted(id(), checkout.entry(), checkout.screening(), checkout.buyer(),
                checkout.reservation(), outcome, NOW);
    }

    private static String count(StringRedisTemplate redis, Checkout checkout) {
        return (String) redis.opsForHash().get("booking:screening:" + checkout.screening() + ":admission",
                "checkoutCount");
    }

    private static void awaitRelease(StringRedisTemplate redis, Checkout checkout) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!"0".equals(count(redis, checkout)) && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private record Checkout(String screening, String entry, String buyer, String token, String reservation) {
    }

    private static final class RedisFixture implements AutoCloseable {
        private final LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("TICKETING_STAGE3_REDIS_PORT")));
        private final StringRedisTemplate redis;
        private final AdmissionStore admissions;
        private final CheckoutReleaseWorker worker;
        private final CheckoutReleaseListener listener;

        private RedisFixture() {
            connection.afterPropertiesSet();
            redis = new StringRedisTemplate(connection);
            var json = new ObjectMapper();
            admissions = new RedisAdmissionStore(redis, connection, json, new SimpleMeterRegistry());
            worker = new CheckoutReleaseWorker(new RedisCheckoutReleaseStore(redis), Clock.fixed(NOW, ZoneOffset.UTC));
            listener = new CheckoutReleaseListener(json, worker);
        }

        @Override
        public void close() {
            connection.destroy();
        }
    }
}
