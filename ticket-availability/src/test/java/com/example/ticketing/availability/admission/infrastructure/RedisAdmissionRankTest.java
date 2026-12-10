package com.example.ticketing.availability.admission.infrastructure;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfEnvironmentVariable(named = "TICKETING_STAGE2_REDIS_PORT", matches = "[0-9]+")
class RedisAdmissionRankTest {
    private static final DefaultRedisScript<String> QUEUE = new DefaultRedisScript<>();

    static {
        QUEUE.setLocation(new ClassPathResource("redis/admission/queue.lua"));
        QUEUE.setResultType(String.class);
    }

    @Test
    @DisplayName("일반 대기 갱신은 순번 조회 한 번으로 같은 순번과 갱신 기한을 반환한다")
    void ordinaryHeartbeatReusesItsOwnRank() {
        var connection = new LettuceConnectionFactory("127.0.0.1",
                Integer.parseInt(System.getenv("TICKETING_STAGE2_REDIS_PORT")));
        connection.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(connection);
            var baseline = ordinaryHeartbeat(redis, "0");
            var optimized = ordinaryHeartbeat(redis, "1");

            assertEquals(2, baseline.lookups());
            assertEquals(1, optimized.lookups());
        } finally {
            connection.destroy();
        }
    }

    private static Heartbeat ordinaryHeartbeat(StringRedisTemplate redis, String deduplicate) {
        String id = UUID.randomUUID().toString();
        String state = "ticket:screening:" + id + ":admission";
        String stock = "ticket:screening:" + id + ":stock";
        String first = id + "-first";
        String second = id + "-second";
        try {
            redis.opsForHash().putAll(state, Map.of("opensAt", "500", "closesAt", "100000",
                    "capacity", "1", "checkoutCount", "0", "waitingLimit", "10", "lastIssuedNumber", "0"));
            redis.opsForValue().set(stock, "ready");
            redis.execute(QUEUE, List.of(), "JOIN", first, first, "token", "1000", id, "join", "31000");
            redis.execute(QUEUE, List.of(), "JOIN", second, second, "token", "1000", id, "join", "31000");
            long before = rankLookups(redis);
            String output = redis.execute(QUEUE, List.of(), "HEARTBEAT", second, second, "token", "2000",
                    "poll", "request-time", "32000", deduplicate);
            long lookups = rankLookups(redis) - before;

            var view = new ObjectMapper().readTree(output);
            assertEquals("OK", view.path("code").asText());
            assertEquals("WAITING", view.path("status").asText());
            assertEquals(2, view.path("queueNumber").asInt());
            assertEquals(2, view.path("position").asInt());
            assertEquals("2000", view.path("lastRenewedAt").asText());
            assertEquals("32000", view.path("expiresAt").asText());
            assertEquals("32000", redis.opsForHash().get("ticket:entry:" + second, "expiresAt"));
            assertEquals(output, redis.execute(QUEUE, List.of(), "HEARTBEAT", second, second, "token", "2100",
                    "poll", "request-time", "", deduplicate));
            return new Heartbeat(lookups);
        } finally {
            redis.delete(List.of(state, stock, "ticket:screening:" + id + ":waiting",
                    "ticket:screening:" + id + ":expiry", "ticket:entry:" + first, "ticket:entry:" + second,
                    "ticket:entry:" + second + ":poll:poll", "ticket:buyer:" + first, "ticket:buyer:" + second,
                    "ticket:buyer:" + first + ":join:join", "ticket:buyer:" + second + ":join:join"));
        }
    }

    private static long rankLookups(StringRedisTemplate redis) {
        var stats = redis.execute((org.springframework.data.redis.core.RedisCallback<java.util.Properties>)
                connection -> connection.serverCommands().info("commandstats"));
        String counter = stats.getProperty("cmdstat_zrank", "calls=0");
        return Long.parseLong(counter.split(",")[0].substring("calls=".length()));
    }

    private record Heartbeat(long lookups) {
    }
}
