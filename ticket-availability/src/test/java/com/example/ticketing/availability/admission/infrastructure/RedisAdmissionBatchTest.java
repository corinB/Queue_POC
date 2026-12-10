package com.example.ticketing.availability.admission.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.ticketing.availability.admission.application.QueueAdmission;
import com.example.ticketing.availability.admission.application.QueueEntryView;
import com.example.ticketing.availability.admission.presentation.QueueAdmissionController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "TICKETING_STAGE2_REDIS_PORT", matches = "[0-9]+")
class RedisAdmissionBatchTest {
    private static final long NOW = Instant.parse("2026-12-10T12:00:00Z").toEpochMilli();
    private static final long EXPIRES = NOW + 20_000;
    private static final long CLOSES = NOW + 60_000;
    private static final long DEADLINE = NOW + 30_000;
    private static final String DEADLINES = "ticket:admitted:deadlines";
    private static final DefaultRedisScript<String> TRANSITION = new DefaultRedisScript<>();

    static {
        TRANSITION.setLocation(new ClassPathResource("redis/admission/queue.lua"));
        TRANSITION.setResultType(String.class);
    }

    private final ObjectMapper json = new ObjectMapper();
    private final String screeningId = UUID.randomUUID().toString();
    private final String prefix = "ticket:screening:" + screeningId;
    private final Set<String> keys = new HashSet<>();
    private final List<Applicant> applicants = new ArrayList<>();
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;

    @BeforeEach
    void connect() {
        connection = newConnection();
        redis = new StringRedisTemplate(connection);
    }

    @AfterEach
    void disconnect() {
        try {
            if (redis != null && !keys.isEmpty()) {
                for (Applicant applicant : applicants) {
                    redis.opsForZSet().remove(DEADLINES, applicant.reservation(), applicant.reservation() + "-single");
                }
                redis.delete(keys);
            }
        } finally {
            if (connection != null) {
                connection.destroy();
            }
        }
    }

    @Test
    @DisplayName("열 후보를 요청 배열 순서와 무관하게 선착순으로 확정하고 결과는 입력 순서로 반환한다")
    void admitsOnlyContinuousHeadInQueueOrder() {
        seed(10);
        List<Applicant> queue = IntStream.rangeClosed(1, 11).mapToObj(this::join).toList();
        IntStream.range(0, 10).forEach(index -> {
            JsonNode result = heartbeat(queue.get(index), NOW + 1, EXPIRES, true);
            assertEquals("HEARTBEAT", code(result));
            assertTrue(result.path("windowEligible").asBoolean());
            assertEquals(index + 1, result.path("position").asInt());
        });
        JsonNode beyondCapacity = heartbeat(queue.get(10), NOW + 1, EXPIRES, true);
        assertEquals("OK", code(beyondCapacity));
        assertFalse(beyondCapacity.path("windowEligible").asBoolean());

        List<Applicant> reversed = queue.subList(0, 10).reversed();
        JsonNode results = batch(redis, "window", NOW + 2, DEADLINE, reversed);

        assertEquals(10, results.size());
        for (int index = 0; index < reversed.size(); index++) {
            Applicant applicant = reversed.get(index);
            assertAdmitted(results.get(index), applicant, applicant.reservation(), DEADLINE);
            assertNull(redis.opsForZSet().score(prefix + ":expiry", applicant.entry()));
        }
        assertEquals("10", checkoutCount());
        assertEquals(List.of(queue.get(10).entry()), new ArrayList<>(redis.opsForZSet().range(prefix + ":waiting", 0, -1)));
    }

    @Test
    @DisplayName("후보 목록에 유효한 선두가 없으면 뒤 후보의 대기 갱신과 기존 순번을 보존한다")
    void missingHeadDoesNotConsumeCapacityOrRollBackHeartbeat() {
        seed(2);
        Applicant head = join(1);
        Applicant second = join(2);
        assertEquals("HEARTBEAT", code(heartbeat(second, NOW + 1, EXPIRES, true)));

        JsonNode waiting = batch(redis, "window", NOW + 2, DEADLINE, List.of(second)).get(0);

        assertEquals("OK", code(waiting));
        assertEquals("WAITING", waiting.path("status").asText());
        assertEquals(2, waiting.path("position").asInt());
        assertEquals(NOW + 1, waiting.path("lastRenewedAt").asLong());
        assertEquals(EXPIRES, waiting.path("expiresAt").asLong());
        assertEquals((double) EXPIRES, redis.opsForZSet().score(prefix + ":expiry", second.entry()));
        assertEquals(List.of(head.entry(), second.entry()), new ArrayList<>(redis.opsForZSet().range(prefix + ":waiting", 0, -1)));
        assertEquals("0", checkoutCount());
    }

    @Test
    @DisplayName("확정 시점에 만료된 선두를 정리하고 아직 유효한 다음 후보를 입장시킨다")
    void usesCurrentExpiryAtBatchCommit() {
        seed(2);
        Applicant head = join(1);
        Applicant second = join(2);
        heartbeat(head, NOW + 1, NOW + 10, true);
        heartbeat(second, NOW + 1, EXPIRES, true);

        JsonNode results = batch(redis, "window", NOW + 10, DEADLINE, List.of(second, head));

        assertAdmitted(results.get(0), second, second.reservation(), DEADLINE);
        assertEquals("ENDED", results.get(1).path("status").asText());
        assertEquals("EXPIRED", results.get(1).path("reason").asText());
        assertNull(redis.opsForValue().get(head.ownerKey()));
        assertEquals("1", checkoutCount());
    }

    @Test
    @DisplayName("후보 수집 이후 소유권이 바뀌거나 회차가 닫히면 정원을 확정하지 않는다")
    void rechecksOwnershipAndCloseAtCommit() {
        seed(2);
        Applicant head = join(1);
        Applicant second = join(2);
        heartbeat(head, NOW + 1, EXPIRES, true);
        heartbeat(second, NOW + 1, EXPIRES, true);
        redis.opsForValue().set(head.ownerKey(), "replacement-entry");

        JsonNode ownershipResults = batch(redis, "ownership", NOW + 2, DEADLINE, List.of(head));
        assertTrue(ownershipResults.isArray());
        assertNotEquals("ADMITTED", ownershipResults.get(0).path("status").asText());
        assertEquals("replacement-entry", redis.opsForValue().get(head.ownerKey()));
        assertEquals("0", checkoutCount());

        JsonNode closed = batch(redis, "close", CLOSES, CLOSES, List.of(second)).get(0);
        assertEquals("ENDED", closed.path("status").asText());
        assertEquals("CLOSED", closed.path("reason").asText());
        assertEquals("0", checkoutCount());
    }

    @Test
    @DisplayName("서로 다른 Redis 연결의 두 배치와 단건이 경합해도 같은 최초 예매와 기한을 반환한다")
    void singleAndBatchShareTheCommittedResult() throws Exception {
        seed(1);
        Applicant head = join(1);
        Applicant second = join(2);
        heartbeat(head, NOW + 1, EXPIRES, true);
        heartbeat(second, NOW + 1, EXPIRES, true);
        LettuceConnectionFactory otherConnection = newConnection();
        LettuceConnectionFactory thirdConnection = newConnection();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            StringRedisTemplate other = new StringRedisTemplate(otherConnection);
            StringRedisTemplate third = new StringRedisTemplate(thirdConnection);
            CountDownLatch ready = new CountDownLatch(3);
            CountDownLatch start = new CountDownLatch(1);
            var single = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return execute(other, "ADMIT", head.entry(), head.buyer(), head.token(), millis(NOW + 2),
                        head.poll(), head.reservation() + "-single", head.order() + "-single", millis(DEADLINE), "1");
            });
            var batch = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return batch(redis, "window", NOW + 3, DEADLINE + 1, List.of(head, second));
            });
            var otherBatch = executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return batch(third, "other-window", NOW + 4, DEADLINE + 2, List.of(head));
            });
            boolean allReady = ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(allReady);

            JsonNode singleResult = single.get(10, TimeUnit.SECONDS);
            JsonNode batchResults = batch.get(10, TimeUnit.SECONDS);
            String reservation = singleResult.path("reservationId").asText();
            assertTrue(List.of(head.reservation(), head.reservation() + "-single").contains(reservation));
            long winningDeadline = singleResult.path("purchaseDeadline").asLong();
            if (reservation.equals(head.reservation())) {
                assertTrue(List.of(DEADLINE + 1, DEADLINE + 2).contains(winningDeadline));
            } else {
                assertEquals(DEADLINE, winningDeadline);
            }
            assertAdmitted(singleResult, head, reservation, winningDeadline);
            assertEquals(singleResult, batchResults.get(0));
            assertEquals(singleResult, otherBatch.get(10, TimeUnit.SECONDS).get(0));
            assertEquals("WAITING", batchResults.get(1).path("status").asText());
            assertEquals("1", checkoutCount());
            assertEquals(List.of(second.entry()), new ArrayList<>(redis.opsForZSet().range(prefix + ":waiting", 0, -1)));
        } finally {
            thirdConnection.destroy();
            otherConnection.destroy();
        }
    }

    @Test
    @DisplayName("배치 확정 응답을 잃은 뒤 같은 요청을 재전송하면 최초 결과만 다시 반환한다")
    void retryAfterDiscardedCommitResultReturnsOriginalReservation() {
        seed(1);
        Applicant head = join(1);
        heartbeat(head, NOW + 1, EXPIRES, true);

        batch(redis, "lost-response", NOW + 2, DEADLINE, List.of(head));
        assertEquals("1", checkoutCount());
        assertEquals((double) DEADLINE, redis.opsForZSet().score(DEADLINES, head.reservation()));

        JsonNode retryHeartbeat = heartbeat(head, NOW + 4, EXPIRES + 1, true);
        JsonNode retryBatch = batch(redis, "new-window", NOW + 5, DEADLINE + 7, List.of(head)).get(0);

        assertAdmitted(retryBatch, head, head.reservation(), DEADLINE);
        assertEquals(NOW + 2, retryBatch.path("observedAt").asLong());
        assertEquals(retryHeartbeat, retryBatch);
        assertEquals(head.order(), redis.opsForHash().get(head.entryKey(), "orderId"));
        assertEquals((double) DEADLINE, redis.opsForZSet().score(DEADLINES, head.reservation()));
        assertEquals("1", checkoutCount());
    }

    @Test
    @DisplayName("Redis 확정 응답이 유실되면 503을 반환하고 독립 어댑터의 재전송은 최초 입장 결과를 돌려준다")
    void lostRedisReplyReturnsUnavailableAndOtherAdapterReplaysCommit() {
        seed(1);
        Applicant head = join(1);
        Instant firstAttempt = Instant.ofEpochMilli(NOW + 1);
        Instant replayAttempt = firstAttempt.plusSeconds(10);
        var input = new QueueAdmissionController.PollInput(firstAttempt);
        var lostReplyRedis = new StringRedisTemplate(connection) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... arguments) {
                T response = super.execute(script, keys, arguments);
                if ("ADMIT_BATCH".equals(arguments[0])) {
                    throw new DataRetrievalFailureException("Simulated loss of committed Redis response");
                }
                return response;
            }
        };

        LettuceConnectionFactory replayConnection = newConnection();
        try {
            var failingController = controller(lostReplyRedis, firstAttempt);
            var replayController = controller(new StringRedisTemplate(replayConnection), replayAttempt);
            var failure = failingController.poll(head.entry(), head.buyer(), head.token(), head.pollKey(), input);
            assertEquals(503, failure.getStatusCode().value());
            assertEquals(Map.of("code", "UNAVAILABLE", "message", "UNAVAILABLE"), failure.getBody());
            assertEquals("1", checkoutCount());
            String reservation = (String) redis.opsForHash().get(head.entryKey(), "reservationId");
            assertNotNull(reservation);

            var replay = replayController.poll(head.entry(), head.buyer(), head.token(), head.pollKey(), input);

            assertEquals(200, replay.getStatusCode().value());
            var admitted = (QueueEntryView) replay.getBody();
            assertNotNull(admitted);
            assertEquals("ADMITTED", admitted.status());
            assertEquals(reservation, admitted.reservationId());
            assertEquals(firstAttempt, admitted.admittedAt());
            assertEquals(Instant.ofEpochMilli(CLOSES), admitted.purchaseDeadline());
            assertEquals("1", checkoutCount());
        } finally {
            replayConnection.destroy();
            String reservation = (String) redis.opsForHash().get(head.entryKey(), "reservationId");
            if (reservation != null) {
                redis.opsForZSet().remove(DEADLINES, reservation);
                redis.delete("ticket:admitted:" + reservation);
            }
        }
    }

    private QueueAdmissionController controller(StringRedisTemplate client, Instant time) {
        Clock clock = Clock.fixed(time, ZoneOffset.UTC);
        var adapter = new RedisAdmission(client, json, clock, new SimpleMeterRegistry(), true, true, false);
        var admission = new QueueAdmission(adapter, null, null, adapter, null, clock, Duration.ofSeconds(5));
        return new QueueAdmissionController(admission);
    }

    private void seed(int capacity) {
        keys.addAll(List.of(prefix + ":admission", prefix + ":stock", prefix + ":waiting", prefix + ":expiry"));
        redis.opsForHash().putAll(prefix + ":admission", Map.of(
                "opensAt", millis(NOW - 1), "closesAt", millis(CLOSES), "capacity", millis(capacity),
                "checkoutCount", "0", "waitingLimit", "20", "lastIssuedNumber", "0"));
        redis.opsForHash().put(prefix + ":stock", "available", "20");
    }

    private Applicant join(int index) {
        String id = screeningId + "-" + index;
        Applicant applicant = new Applicant("entry-" + id, "buyer-" + id, "token-" + id,
                "poll-" + id, "reservation-" + id, "order-" + id);
        applicants.add(applicant);
        String joinKey = hash("join-" + id);
        keys.addAll(List.of(applicant.ownerKey(), applicant.entryKey(), applicant.ownerKey() + ":join:" + joinKey,
                applicant.entryKey() + ":poll:" + applicant.poll(), "ticket:admitted:" + applicant.reservation(),
                "ticket:admitted:" + applicant.reservation() + "-single"));
        JsonNode result = execute(redis, "JOIN", applicant.entry(), applicant.buyer(), applicant.token(),
                millis(NOW), screeningId, joinKey, millis(NOW + 10_000));
        assertEquals("CREATED", code(result));
        return applicant;
    }

    private JsonNode heartbeat(Applicant applicant, long now, long expiresAt, boolean window) {
        return execute(redis, "HEARTBEAT", applicant.entry(), applicant.buyer(), applicant.token(), millis(now),
                applicant.poll(), Instant.ofEpochMilli(NOW).toString(), millis(expiresAt), "1", window ? "1" : "0");
    }

    private JsonNode batch(StringRedisTemplate client, String window, long now, long deadline,
                           List<Applicant> candidates) {
        List<String> arguments = new ArrayList<>(List.of("ADMIT_BATCH", screeningId, "", "", millis(now),
                millis(deadline), window));
        for (Applicant candidate : candidates) {
            arguments.addAll(List.of(candidate.entry(), candidate.buyer(), candidate.token(), candidate.poll(),
                    candidate.reservation(), candidate.order()));
        }
        JsonNode results = execute(client, arguments.toArray(String[]::new));
        assertTrue(results.isArray(), () -> "ADMIT_BATCH returns an array, actual response " + results);
        return results;
    }

    private JsonNode execute(StringRedisTemplate client, String... arguments) {
        String result = client.execute(TRANSITION, List.of(), (Object[]) arguments);
        assertNotNull(result);
        return json.readTree(result);
    }

    private String checkoutCount() {
        return (String) redis.opsForHash().get(prefix + ":admission", "checkoutCount");
    }

    private void assertAdmitted(JsonNode result, Applicant applicant, String reservation, long deadline) {
        assertNotNull(result);
        assertEquals("OK", code(result));
        assertEquals(applicant.entry(), result.path("entryId").asText());
        assertEquals("ADMITTED", result.path("status").asText());
        assertEquals(reservation, result.path("reservationId").asText());
        assertEquals(deadline, result.path("purchaseDeadline").asLong());
        assertEquals(applicant.entry(), redis.opsForValue().get("ticket:admitted:" + reservation));
    }

    private static String code(JsonNode result) {
        assertNotNull(result);
        return result.path("code").asText();
    }

    private static LettuceConnectionFactory newConnection() {
        int port = Integer.parseInt(System.getenv("TICKETING_STAGE2_REDIS_PORT"));
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port));
        factory.afterPropertiesSet();
        return factory;
    }

    private static String millis(long time) {
        return Long.toString(time);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Applicant(String entry, String buyer, String token, String pollKey, String reservation, String order) {
        String poll() {
            return hash(pollKey);
        }

        String entryKey() {
            return "ticket:entry:" + entry;
        }

        String ownerKey() {
            return "ticket:buyer:" + buyer;
        }
    }
}
