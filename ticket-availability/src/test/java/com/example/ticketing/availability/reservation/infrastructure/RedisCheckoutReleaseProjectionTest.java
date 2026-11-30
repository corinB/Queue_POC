package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseRegistration;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWorkStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.example.ticketing.availability.reservation.application.CheckoutReleaseWork.Outcome.SOLD;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TICKETING_RELEASE_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisCheckoutReleaseProjectionTest {
    private static final String PENDING = "booking:checkout-release:pending";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-10T10:02:03.123456Z");
    private final CheckoutReleaseWork work = new CheckoutReleaseWork(UUID.randomUUID().toString(), "screening", "buyer",
            "reservation", "order", SOLD, OCCURRED_AT, UUID.randomUUID().toString());
    private final String workKey = "booking:checkout-release:work:" + work.entryId();
    private final ObjectMapper json = new ObjectMapper();
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private RedisCheckoutReleaseProjection projection;

    @BeforeEach
    void connect() {
        int port = Integer.parseInt(System.getenv("TICKETING_RELEASE_TEST_REDIS_PORT"));
        var configuration = new RedisStandaloneConfiguration("127.0.0.1", port);
        configuration.setDatabase(9);
        connection = new LettuceConnectionFactory(configuration);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        projection = new RedisCheckoutReleaseProjection(redis, json);
    }

    @AfterEach
    void disconnect() {
        redis.opsForZSet().remove(PENDING, work.entryId());
        redis.delete(workKey);
        connection.destroy();
    }

    @Test
    @DisplayName("반환 대상과 검색 인덱스를 등록하고 같은 작업의 재등록은 처리된 인덱스를 되살리지 않는다")
    void registersAndPreservesConsumedIndex() {
        boolean registered = projection.register(work);
        assertEquals(1L, redis.opsForZSet().count(PENDING, OCCURRED_AT.toEpochMilli(), OCCURRED_AT.toEpochMilli()));
        assertTrue(registered);
        var payload = json.readTree(redis.opsForValue().get(workKey));
        assertEquals(work.eventId(), payload.path("eventId").asText());
        assertEquals("CheckoutReleaseReady", payload.path("eventType").asText());
        assertEquals(1, payload.path("schemaVersion").asInt());
        assertEquals(work.entryId(), payload.path("entryId").asText());
        assertEquals(work.screeningId(), payload.path("screeningId").asText());
        assertEquals(work.buyerId(), payload.path("buyerId").asText());
        assertEquals(work.reservationId(), payload.path("reservationId").asText());
        assertEquals(work.orderId(), payload.path("orderId").asText());
        assertEquals("SOLD", payload.path("outcome").asText());
        assertEquals(OCCURRED_AT.toString(), payload.path("occurredAt").asText());
        assertTrue(projection.register(work));
        assertEquals((double) OCCURRED_AT.toEpochMilli(), redis.opsForZSet().score(PENDING, work.entryId()));

        redis.opsForZSet().remove(PENDING, work.entryId());
        assertTrue(projection.register(work));
        assertNull(redis.opsForZSet().score(PENDING, work.entryId()));
        assertEquals(payload, json.readTree(redis.opsForValue().get(workKey)));
    }

    @Test
    @DisplayName("같은 신청의 다른 작업은 저장된 내용과 기존 인덱스에 영향을 주지 않는다")
    void rejectsConflictWithoutChangingPayloadOrIndex() {
        assertTrue(projection.register(work));
        String stored = redis.opsForValue().get(workKey);
        var mismatch = new CheckoutReleaseWork(work.entryId(), work.screeningId(), work.buyerId(), work.reservationId(),
                work.orderId(), work.outcome(), OCCURRED_AT.plusSeconds(60), UUID.randomUUID().toString());

        assertFalse(projection.register(mismatch));
        assertEquals(stored, redis.opsForValue().get(workKey));
        assertEquals((double) OCCURRED_AT.toEpochMilli(), redis.opsForZSet().score(PENDING, work.entryId()));
    }

    @Test
    @DisplayName("인덱스 자료구조가 잘못되면 반환 작업 문자열도 쓰지 않는다")
    void wrongIndexTypeDoesNotLeavePartialWork() {
        redis.opsForValue().set(PENDING, "existing-wrong-type");
        try {
            assertThrows(DataAccessException.class, () -> projection.register(work));
            assertNull(redis.opsForValue().get(workKey));
            assertEquals("existing-wrong-type", redis.opsForValue().get(PENDING));
        } finally {
            redis.delete(PENDING);
        }
    }

    @Test
    @DisplayName("Redis 응답을 잃으면 DB 반영 확인을 남기지 않고 재시도로 같은 작업만 확인한다")
    void acknowledgesAfterRedisReplyOrIdenticalReplay() {
        var lostReply = new StringRedisTemplate(connection) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                T result = super.execute(script, keys, args);
                assertEquals(1L, result);
                throw new RedisConnectionFailureException("test drops the committed Redis reply");
            }
        };
        var recorded = new ArrayList<CheckoutReleaseWork>();
        var store = new CheckoutReleaseWorkStore() {
            @Override
            public void record(CheckoutReleaseWork work) {
                throw new AssertionError("registration cannot create DB work");
            }

            @Override
            public List<CheckoutReleaseWork> pending(CheckoutReleaseWork after, int limit) {
                return List.of(work);
            }

            @Override
            public void markRegistered(CheckoutReleaseWork work, Instant registeredAt) {
                assertEquals(OCCURRED_AT, registeredAt);
                recorded.add(work);
            }
        };
        Clock clock = Clock.fixed(OCCURRED_AT, ZoneOffset.UTC);
        var first = new CheckoutReleaseRegistration(store, new RedisCheckoutReleaseProjection(lostReply, json), clock, Optional.empty());
        assertThrows(RedisConnectionFailureException.class, () -> first.register(work));
        assertTrue(recorded.isEmpty());
        String committed = redis.opsForValue().get(workKey);
        assertNotNull(committed);
        assertEquals((double) OCCURRED_AT.toEpochMilli(), redis.opsForZSet().score(PENDING, work.entryId()));

        var retry = new CheckoutReleaseRegistration(store, projection, clock, Optional.empty());
        var conflict = new CheckoutReleaseWork(work.entryId(), work.screeningId(), work.buyerId(), work.reservationId(),
                work.orderId(), work.outcome(), OCCURRED_AT, UUID.randomUUID().toString());
        assertThrows(IllegalStateException.class, () -> retry.register(conflict));
        assertTrue(recorded.isEmpty());
        retry.register(work);
        assertEquals(List.of(work), recorded);
        assertEquals(committed, redis.opsForValue().get(workKey));
        assertEquals(1L, redis.opsForZSet().count(PENDING, OCCURRED_AT.toEpochMilli(), OCCURRED_AT.toEpochMilli()));
    }
}
