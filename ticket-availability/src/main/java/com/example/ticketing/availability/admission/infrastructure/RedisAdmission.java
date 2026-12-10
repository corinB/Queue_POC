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
import java.util.ArrayList;
import java.util.UUID;

import com.example.ticketing.availability.admission.application.AdmissionCheckoutSettlement;
import com.example.ticketing.availability.admission.application.AdmissionOperations;
import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.admission.application.AdmittedEntryReader;
import com.example.ticketing.availability.admission.application.QueueEntryView;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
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
    private final String deduplicateRank;
    private final String batchEntryWindow;
    private final boolean observeRankLookups;
    private final Map<String, PollCounters> pollCounters;

    private record PollCounters(Counter operations, Counter rankLookups) {
    }

    public RedisAdmission(StringRedisTemplate redis, ObjectMapper json, Clock clock, MeterRegistry meters,
                          @Value("${ticketing.admission.deduplicate-rank-lookup:false}") boolean deduplicateRank,
                          @Value("${ticketing.admission.batch-entry-window:false}") boolean batchEntryWindow,
                          @Value("${ticketing.admission.observe-rank-lookups:false}") boolean observeRankLookups) {
        this.redis = redis;
        this.json = json;
        this.clock = clock;
        this.deduplicateRank = deduplicateRank ? "1" : "0";
        this.batchEntryWindow = batchEntryWindow ? "1" : "0";
        this.observeRankLookups = observeRankLookups;
        this.pollCounters = observeRankLookups ? createPollCounters(meters) : Map.of();
        Gauge.builder("ticketing.admission.deduplicate.rank.lookup", () -> deduplicateRank ? 1 : 0).register(meters);
        Gauge.builder("ticketing.admission.batch.entry.window", () -> batchEntryWindow ? 1 : 0).register(meters);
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
                expiresAt == null ? "" : millis(expiresAt), deduplicateRank, batchEntryWindow,
                observeRankLookups ? "1" : "0");
    }

    @Override
    public Optional<Instant> closesAt(String screeningId) {
        Object value = redis.opsForHash().get(PREFIX + "screening:" + screeningId + ":admission", "closesAt");
        return value == null ? Optional.empty() : Optional.of(Instant.ofEpochMilli(Long.parseLong(value.toString())));
    }

    @Override
    public Result admit(String entryId, String buyerId, String token, String key, String reservationId,
                        String orderId, Instant now, Instant deadline) {
        return execute("ADMIT", entryId, buyerId, token, now, idempotency(key), reservationId, orderId, millis(deadline),
                deduplicateRank, observeRankLookups ? "1" : "0");
    }

    @Override
    public List<Result> admitBatch(String screeningId, List<EntryCandidate> candidates, Instant now, Instant deadline) {
        var args = new ArrayList<>(List.of("ADMIT_BATCH", screeningId, "", "", millis(now), millis(deadline),
                UUID.randomUUID().toString()));
        for (var candidate : candidates) {
            args.addAll(List.of(candidate.entryId(), candidate.buyerId(), candidate.token(),
                    idempotency(candidate.idempotencyKey()), candidate.reservationId(), candidate.orderId()));
        }
        if (observeRankLookups) {
            args.add("1");
        }
        var payload = execute(args);
        if (!payload.isArray() || payload.size() != candidates.size()) {
            throw new DataRetrievalFailureException("Batch admission returned an unexpected number of results");
        }
        var results = new ArrayList<Result>(candidates.size());
        for (var result : payload) {
            results.add(toResult(result));
        }
        return results;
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
        var arguments = new ArrayList<>(List.of(action, entryId, buyer, token, millis(now)));
        arguments.addAll(List.of(data));
        return toResult(execute(arguments));
    }

    private tools.jackson.databind.JsonNode execute(List<String> arguments) {
        String result = redis.execute(TRANSITION, List.of(), arguments.toArray());
        if (result == null) {
            throw new DataRetrievalFailureException("Admission command returned no result");
        }
        int metricsStart = observeRankLookups ? result.lastIndexOf('\n') : -1;
        if (metricsStart < 0) {
            return json.readTree(result);
        }
        int pathStart = result.indexOf(':', metricsStart);
        var counters = pollCounters.get(result.substring(pathStart + 1));
        if (counters != null) {
            counters.operations().increment();
            counters.rankLookups().increment(Integer.parseInt(result.substring(metricsStart + 1, pathStart)));
        }
        return json.readTree(result.substring(0, metricsStart));
    }

    private static Map<String, PollCounters> createPollCounters(MeterRegistry meters) {
        var counters = new java.util.HashMap<String, PollCounters>();
        for (String path : List.of("ordinary", "candidate", "recheck", "single", "batch", "replay")) {
            counters.put(path, new PollCounters(meters.counter("ticketing.admission.poll.operations", "path", path),
                    meters.counter("ticketing.admission.poll.rank.lookups", "path", path)));
        }
        return Map.copyOf(counters);
    }

    private Result toResult(tools.jackson.databind.JsonNode payload) {
        if (!payload.hasNonNull("entryId")) {
            return new Result(payload.path("code").asText(), null, null);
        }
        var view = new QueueEntryView(payload.path("entryId").asText(), payload.path("screeningId").asText(),
                payload.path("queueNumber").asLong(), instant(payload.path("observedAt").asText()),
                payload.path("status").asText(), number(payload, "position"), time(payload, "lastRenewedAt"),
                time(payload, "expiresAt"), string(payload, "reservationId"), time(payload, "admittedAt"),
                time(payload, "purchaseDeadline"), string(payload, "reason"));
        return new Result(payload.path("code").asText(), view, string(payload, "token"),
                payload.path("windowEligible").asBoolean());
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
