package com.example.ticketing.availability.admission.infrastructure;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.ticketing.availability.admission.application.AdmissionCheckoutSettlement;
import com.example.ticketing.availability.admission.application.AdmissionOperations;
import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.admission.application.AdmittedEntryReader;
import com.example.ticketing.availability.admission.application.QueueEntryView;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
public class RedisAdmission implements AdmissionOperations, AdmittedEntryReader, AdmissionCheckoutSettlement {
    private static final DefaultRedisScript<String> TRANSITION = new DefaultRedisScript<>();
    private static final String PREFIX = "ticket:";

    static {
        TRANSITION.setLocation(new ClassPathResource("redis/admission/queue.lua"));
        TRANSITION.setResultType(String.class);
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Clock clock;

    public RedisAdmission(StringRedisTemplate redis, ObjectMapper json, Clock clock) {
        this.redis = redis;
        this.json = json;
        this.clock = clock;
    }

    @Override
    public Result join(String entryId, String token, String buyerId, String screeningId, String key,
                       Instant now, Instant expiresAt) {
        return execute("JOIN", entryId, buyerId, token, now, screeningId, idempotency(key), millis(expiresAt));
    }

    @Override
    public Result get(String entryId, String buyerId, String token, Instant now) {
        return execute("GET", entryId, buyerId, token, now);
    }

    @Override
    public Result heartbeat(String entryId, String buyerId, String token, String key, Instant requestedAt,
                            Instant now, Instant expiresAt) {
        return execute("HEARTBEAT", entryId, buyerId, token, now, idempotency(key), String.valueOf(requestedAt),
                expiresAt == null ? "" : millis(expiresAt));
    }

    @Override
    public Optional<Instant> closesAt(String screeningId) {
        Object value = redis.opsForHash().get(PREFIX + "screening:" + screeningId + ":admission", "closesAt");
        return value == null ? Optional.empty() : Optional.of(Instant.ofEpochMilli(Long.parseLong(value.toString())));
    }

    @Override
    public Result admit(String entryId, String buyerId, String token, String key, String reservationId,
                        String orderId, Instant now, Instant deadline) {
        return execute("ADMIT", entryId, buyerId, token, now, idempotency(key), reservationId, orderId, millis(deadline));
    }

    @Override
    public Result withdraw(String entryId, String buyerId, String token, Instant now) {
        return execute("WITHDRAW", entryId, buyerId, token, now);
    }

    @Override
    public boolean finish(String entryId, String buyerId, String screeningId) {
        return "OK".equals(execute("FINISH", entryId, buyerId, "", clock.instant(), screeningId).code());
    }

    @Override
    public Optional<AdmittedEntry> findAdmittedEntry(String reservationId) {
        String entryId = redis.opsForValue().get(PREFIX + "admitted:" + reservationId);
        if (entryId == null) {
            return Optional.empty();
        }
        Map<Object, Object> entry = redis.opsForHash().entries(PREFIX + "entry:" + entryId);
        if (!reservationId.equals(entry.get("reservationId"))) {
            return Optional.empty();
        }
        return Optional.of(new AdmittedEntry(entryId, (String) entry.get("buyerId"),
                (String) entry.get("screeningId"), reservationId, (String) entry.get("orderId"),
                instant(entry.get("admittedAt")), instant(entry.get("closesAt")), instant(entry.get("purchaseDeadline"))));
    }

    @Override
    public List<AdmittedEntry> findExpired(Instant now, int offset, int limit) {
        if (limit < 1) {
            return List.of();
        }
        var due = redis.opsForZSet().rangeByScore(PREFIX + "admitted:deadlines",
                Double.NEGATIVE_INFINITY, now.toEpochMilli(), offset, limit);
        return due == null ? List.of() : due.stream().map(this::findAdmittedEntry).flatMap(Optional::stream).toList();
    }

    private Result execute(String action, String entryId, String buyer, String token, Instant now, String... data) {
        java.util.ArrayList<String> arguments = new java.util.ArrayList<>(List.of(action, entryId, buyer, token,
                millis(now)));
        arguments.addAll(List.of(data));
        String result = redis.execute(TRANSITION, List.of(), arguments.toArray());
        if (result == null) {
            throw new DataRetrievalFailureException("Admission command returned no result");
        }
        var payload = json.readTree(result);
        if (!payload.hasNonNull("entryId")) {
            return new Result(payload.path("code").asText(), null, null);
        }
        var view = new QueueEntryView(payload.path("entryId").asText(), payload.path("screeningId").asText(),
                payload.path("queueNumber").asLong(), instant(payload.path("observedAt").asText()),
                payload.path("status").asText(), number(payload, "position"), time(payload, "lastRenewedAt"),
                time(payload, "expiresAt"), string(payload, "reservationId"), time(payload, "admittedAt"),
                time(payload, "purchaseDeadline"), string(payload, "reason"));
        return new Result(payload.path("code").asText(), view, string(payload, "token"));
    }

    private static String millis(Instant instant) {
        return String.valueOf(instant.toEpochMilli());
    }

    private static String idempotency(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Long number(tools.jackson.databind.JsonNode value, String name) {
        return value.hasNonNull(name) ? value.path(name).asLong() : null;
    }

    private static String string(tools.jackson.databind.JsonNode value, String name) {
        return value.hasNonNull(name) ? value.path(name).asText() : null;
    }

    private static Instant time(tools.jackson.databind.JsonNode value, String name) {
        return value.hasNonNull(name) ? instant(value.path(name).asText()) : null;
    }

    private static Instant instant(Object value) {
        return Instant.ofEpochMilli(Long.parseLong(value.toString()));
    }
}
