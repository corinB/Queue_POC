package com.example.ticketing.booking.admission.infrastructure;

import com.example.ticketing.booking.admission.application.AdmissionStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_STAGE3_REDIS_PORT", matches = "[0-9]+")
class RedisAdmissionStoreTest {
    private final Instant now = Instant.parse("2026-12-10T09:40:00Z");
    private final Instant closesAt = now.plusSeconds(1200);
    private final String screening = UUID.randomUUID().toString();
    private final String state = "booking:screening:" + screening + ":admission";
    private final String stock = "ticket:screening:" + screening + ":stock";
    private final String readiness = "ticket:screening:" + screening + ":booking-ready";
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private AdmissionStore store;

    @BeforeEach
    void connect() {
        connection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("TICKETING_STAGE3_REDIS_PORT")));
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        store = new RedisAdmissionStore(redis, connection, new ObjectMapper(), new SimpleMeterRegistry());
    }

    @AfterEach
    void disconnect() {
        connection.destroy();
    }

    @Test
    @DisplayName("등록되지 않은 회차는 찾을 수 없음으로 응답하고 불완전한 회차는 접수를 보류한다")
    void distinguishesUnknownAndIncompleteScreenings() {
        assertEquals("NOT_FOUND", requestJoin("A", now).code());

        redis.opsForHash().put(state, "opensAt", Long.toString(now.toEpochMilli()));
        assertEquals("UNAVAILABLE", requestJoin("A", now).code());
    }

    @Test
    @DisplayName("신규 가입 시 개설 근거와 같은 총량의 재고가 모두 필요하다")
    void requiresCommittedReadinessAndMatchingLiveStock() {
        assertEquals("OK", store.register(schedule("first", 1, 100)));
        redis.opsForHash().putAll(stock, Map.of("total", "100", "available", "100", "held", "0"));

        assertEquals("UNAVAILABLE", requestJoin("A", now).code());
        redis.opsForValue().set(readiness, "101");
        assertEquals("UNAVAILABLE", requestJoin("A", now).code());
        redis.opsForValue().set(readiness, "100");
        redis.opsForHash().delete(stock, "held");
        assertEquals("UNAVAILABLE", requestJoin("A", now).code());
        redis.delete(stock);
        assertEquals("UNAVAILABLE", requestJoin("A", now).code());

        assertEquals("0", redis.opsForHash().get(state, "lastIssuedNumber"));
        assertEquals(0L, redis.opsForZSet().size("booking:screening:" + screening + ":waiting"));
        String buyer = screening + "A";
        assertNull(redis.opsForValue().get("booking:buyer:" + buyer));
        assertFalse(redis.hasKey("booking:entry:" + buyer));
        assertTrue(redis.keys("booking:join:" + buyer + ":*").isEmpty());
        redis.opsForHash().putAll(stock, Map.of("total", "100", "available", "0", "held", "0"));
        var received = requestJoin("A", now);
        assertEquals("CREATED", received.code());
        assertEquals(1L, received.entry().queueNumber());
    }

    @Test
    @DisplayName("기존 신청의 재전송은 준비 근거와 재고가 사라져도 원래 결과를 돌려준다")
    void replaysExistingJoinWithoutReadiness() {
        registerReadyScreening(1);
        var created = requestJoin("A", now);
        assertEquals("CREATED", created.code());

        redis.delete(List.of(readiness, stock));
        var replayed = requestJoin("A", now.plusSeconds(1));
        assertEquals("OK", replayed.code());
        assertEquals(created.entry().entryId(), replayed.entry().entryId());
        assertEquals(created.token(), replayed.token());
        assertEquals("1", redis.opsForHash().get(state, "lastIssuedNumber"));
    }

    @Test
    @DisplayName("일정 재전달은 최초 정원과 신청 기록을 보존한다")
    void redeliveryKeepsFirstCapacityAndProgress() {
        registerReadyScreening(2);
        var first = join("A", now);
        heartbeat(first, now);
        assertEquals("PREPARING", await(store.prepare(first, now)).entry().status());
        join("B", now);

        assertEquals("OK", store.register(schedule("first", 4, 100)));
        assertEquals("OK", store.register(schedule("second", 4, 100)));
        assertEquals("CONFLICT", store.register(schedule("conflict", 4, 101)));
        assertEquals("2", redis.opsForHash().get(state, "capacity"));
        assertEquals("2", redis.opsForHash().get(state, "lastIssuedNumber"));
        assertEquals("1", redis.opsForHash().get(state, "checkoutCount"));
    }

    @Test
    @DisplayName("일반 폴링은 ZRANK 한 번으로 같은 순번을 반환한다")
    void ordinaryHeartbeatLooksUpRankOnce() {
        registerReadyScreening(1);
        join("A", now);
        var second = join("B", now);

        long before = rankCalls();
        var result = heartbeat(second, now);

        assertEquals(1, rankCalls() - before);
        assertEquals("OK", result.code());
        assertEquals(2L, result.entry().position());
    }

    @Test
    @DisplayName("배치는 빠진 선두를 건너뛰지 않고 만료 선두만 제거한다")
    void batchRequiresCurrentValidHead() {
        registerReadyScreening(2);
        join("A", now);
        var second = join("B", now.plusSeconds(1));
        var third = join("C", now.plusSeconds(1));
        heartbeat(second, now.plusSeconds(2));
        assertEquals("WAITING",
                await(store.prepareBatch(screening, List.of(second), now.plusSeconds(2))).getFirst().entry().status());
        assertEquals("0", redis.opsForHash().get(state, "checkoutCount"));

        var nextPoll = new AdmissionStore.Candidate(second.entryId(), second.buyerId(), second.token(), "new-poll");
        heartbeat(nextPoll, now.plusSeconds(30));
        heartbeat(third, now.plusSeconds(30));
        var results = await(store.prepareBatch(screening, List.of(third, nextPoll), now.plusSeconds(30)));

        assertEquals(List.of("PREPARING", "PREPARING"), results.stream().map(result -> result.entry().status()).toList());
        assertEquals("2", redis.opsForHash().get(state, "checkoutCount"));
    }

    @Test
    @DisplayName("단건과 배치가 마지막 한 자리를 경합해도 해당 선두만 준비한다")
    void singleAndBatchShareLastSeat() throws Exception {
        registerReadyScreening(1);
        var first = join("A", now);
        var second = join("B", now);
        heartbeat(first, now);
        heartbeat(second, now);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var single = executor.submit(() -> {
                start.await();
                return await(store.prepare(first, now));
            });
            var batch = executor.submit(() -> {
                start.await();
                return await(store.prepareBatch(screening, List.of(second, first), now));
            });
            start.countDown();
            assertEquals("PREPARING", single.get(5, TimeUnit.SECONDS).entry().status());
            assertEquals("WAITING", batch.get(5, TimeUnit.SECONDS).getFirst().entry().status());
        }
        assertEquals("1", redis.opsForHash().get(state, "checkoutCount"));
    }

    @Test
    @DisplayName("준비 종료 확인은 원래 신청의 정원만 한 번 반환한다")
    void confirmedClosureReleasesOnlyOnce() {
        registerReadyScreening(1);
        var first = join("A", now);
        heartbeat(first, now);
        var preparing = await(store.prepare(first, now)).entry();
        assertEquals("PREPARING", preparing.status());
        assertNull(preparing.reservationId());
        assertNull(preparing.purchaseDeadline());
        var closing = await(store.work(first.entryId(), closesAt)).orElseThrow();
        assertEquals("PREPARATION_CLOSING", closing.status());
        assertTrue(await(store.requestConfirmation(first.entryId(), closesAt)).isEmpty());
        assertEquals("1", redis.opsForHash().get(state, "checkoutCount"));

        assertTrue(await(store.closed(closing, closesAt)));
        assertTrue(await(store.closed(closing, closesAt.plusSeconds(1))));

        assertEquals("0", redis.opsForHash().get(state, "checkoutCount"));
        assertEquals("CLOSED", await(store.get(first.entryId(), first.buyerId(), first.token(), closesAt)).entry().reason());
    }

    private void registerReadyScreening(int capacity) {
        assertEquals("OK", store.register(schedule("first", capacity, 100)));
        redis.opsForHash().putAll(stock, Map.of("total", "100", "available", "100", "held", "0"));
        redis.opsForValue().set(readiness, "100");
    }

    private AdmissionStore.Schedule schedule(String eventId, int capacity, int quantity) {
        return new AdmissionStore.Schedule(screening + eventId, screening, now.minusSeconds(60), closesAt,
                closesAt.plusSeconds(60), quantity, capacity, 10);
    }

    private AdmissionStore.Candidate join(String name, Instant time) {
        String id = screening + name;
        assertEquals("CREATED", requestJoin(name, time).code());
        return new AdmissionStore.Candidate(id, id, "token", "poll");
    }

    private AdmissionStore.Result requestJoin(String name, Instant time) {
        String id = screening + name;
        return await(store.join(id, "token", id, screening, "join", time, time.plusSeconds(30)));
    }

    private AdmissionStore.Result heartbeat(AdmissionStore.Candidate candidate, Instant time) {
        return await(store.heartbeat(candidate, time, time, time.plusSeconds(30)));
    }

    private static <T> T await(Mono<T> result) {
        return result.block(Duration.ofSeconds(5));
    }

    private long rankCalls() {
        Properties stats = redis.execute((RedisCallback<Properties>) c -> c.serverCommands().info("commandstats"));
        return Long.parseLong(stats.getProperty("cmdstat_zrank", "calls=0").split(",")[0].substring("calls=".length()));
    }
}
