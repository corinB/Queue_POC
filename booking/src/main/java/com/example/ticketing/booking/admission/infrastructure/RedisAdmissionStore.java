package com.example.ticketing.booking.admission.infrastructure;

import com.example.ticketing.booking.admission.application.AdmissionStore;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

@Repository
public class RedisAdmissionStore implements AdmissionStore {
    private static final DefaultRedisScript<String> REGISTER = script("register.lua");
    private static final DefaultRedisScript<String> TRANSITION = script("queue.lua");
    private static final String DUE = "booking:preparation:due";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public RedisAdmissionStore(StringRedisTemplate redis, ObjectMapper json, MeterRegistry meters) {
        this.redis = redis;
        this.json = json;
        this.meters = meters;
    }

    @Override
    public String register(Schedule schedule) {
        return requireReply(redis.execute(REGISTER,
                List.of("booking:schedule:inbox:" + schedule.eventId(),
                        "booking:screening:" + schedule.screeningId() + ":admission"),
                schedule.screeningId(), millis(schedule.opensAt()), millis(schedule.closesAt()),
                millis(schedule.startsAt()), String.valueOf(schedule.totalQuantity()),
                String.valueOf(schedule.capacity()), String.valueOf(schedule.waitingLimit())));
    }

    @Override
    public Result join(String entryId, String token, String buyerId, String screeningId, String key,
                       Instant now, Instant expiresAt, boolean ready) {
        return result(command("JOIN", entryId, buyerId, token, now, screeningId, digest(key), millis(expiresAt),
                ready ? "1" : "0"));
    }

    @Override
    public Result get(String entryId, String buyerId, String token, Instant now) {
        return result(command("GET", entryId, buyerId, token, now));
    }

    @Override
    public Result heartbeat(Candidate candidate, Instant requestedAt, Instant now, Instant expiresAt) {
        return result(command("HEARTBEAT", candidate.entryId(), candidate.buyerId(), candidate.token(), now,
                digest(candidate.key()), requestedAt.toString(), expiresAt == null ? "" : millis(expiresAt)));
    }

    @Override
    public Result prepare(Candidate candidate, Instant now) {
        return pollCommand("PREPARE", candidate, now);
    }

    @Override
    public List<Result> prepareBatch(String screeningId, List<Candidate> candidates, Instant now) {
        var args = new ArrayList<>(List.of("PREPARE_BATCH", screeningId, "", "", millis(now)));
        for (Candidate candidate : candidates) {
            args.addAll(List.of(candidate.entryId(), candidate.buyerId(), candidate.token(), digest(candidate.key())));
        }
        JsonNode payload = execute(args);
        if (candidates.isEmpty()) return List.of();
        if (!payload.isArray() || payload.size() != candidates.size()) {
            throw new DataRetrievalFailureException("입장 배치 결과 수가 후보 수와 다릅니다");
        }
        var results = new ArrayList<Result>(candidates.size());
        for (JsonNode view : payload) results.add(result(view));
        return results;
    }

    @Override
    public Result finishPoll(Candidate candidate, Instant now) {
        return pollCommand("FINISH_POLL", candidate, now);
    }

    @Override
    public Result withdraw(String entryId, String buyerId, String token, Instant now) {
        return result(command("WITHDRAW", entryId, buyerId, token, now));
    }

    @Override
    public List<String> due(Instant now, int limit) {
        var entries = redis.opsForZSet().rangeByScore(DUE, Double.NEGATIVE_INFINITY, now.toEpochMilli(), 0, limit);
        return entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public Optional<Work> work(String entryId, Instant now) {
        return work(command("WORK", entryId, "", "", now));
    }

    @Override
    public Optional<Work> requestConfirmation(String entryId, Instant now) {
        return work(command("REQUEST_CONFIRMATION", entryId, "", "", now));
    }

    @Override
    public boolean confirmed(Work work, String reservationId, Instant admittedAt, Instant deadline, Instant now) {
        return workCommand("CONFIRMED", work, now, reservationId, millis(admittedAt), millis(deadline));
    }

    @Override
    public boolean closed(Work work, Instant now) {
        return workCommand("CLOSED", work, now);
    }

    @Override
    public void cancellationHandedOff(Work work, Instant now) {
        workCommand("CANCELLATION_HANDED_OFF", work, now, work.reservationId());
    }

    @Override
    public void retry(Work work, Instant retryAt) {
        workCommand("RETRY", work, retryAt, work.status());
    }

    private Result pollCommand(String operation, Candidate candidate, Instant now) {
        return result(command(operation, candidate.entryId(), candidate.buyerId(), candidate.token(), now,
                digest(candidate.key())));
    }

    private boolean workCommand(String operation, Work work, Instant now, String... data) {
        var args = new ArrayList<>(List.of(work.screeningId()));
        args.addAll(List.of(data));
        return "OK".equals(command(operation, work.entryId(), work.buyerId(), "", now, args.toArray(String[]::new))
                .path("code").asText());
    }

    private JsonNode command(String operation, String entryId, String buyer, String token, Instant now, String... data) {
        var args = new ArrayList<>(List.of(operation, entryId, buyer, token, millis(now)));
        args.addAll(List.of(data));
        return execute(args);
    }

    private JsonNode execute(List<String> args) {
        String output = requireReply(redis.execute(TRANSITION, List.of(DUE), args.toArray()));
        int metricsStart = output.lastIndexOf('\n');
        if (metricsStart < 0) return json.readTree(output);
        int separator = output.indexOf(':', metricsStart);
        String path = output.substring(separator + 1);
        meters.counter("ticketing.admission.poll.operations", "path", path).increment();
        meters.counter("ticketing.admission.poll.rank.lookups", "path", path)
                .increment(Integer.parseInt(output.substring(metricsStart + 1, separator)));
        return json.readTree(output.substring(0, metricsStart));
    }

    private static Result result(JsonNode value) {
        String code = value.path("code").asText();
        if (!value.hasNonNull("entryId")) return new Result(code, null, null, false);
        var entry = new Entry(string(value, "entryId"), string(value, "screeningId"), value.path("queueNumber").asLong(),
                instant(value, "observedAt"), string(value, "status"),
                value.hasNonNull("position") ? value.path("position").asLong() : null,
                instant(value, "lastRenewedAt"), instant(value, "expiresAt"), string(value, "reservationId"),
                instant(value, "admittedAt"), instant(value, "purchaseDeadline"), string(value, "reason"));
        return new Result(code, entry, string(value, "token"), value.path("windowEligible").asBoolean());
    }

    private static Optional<Work> work(JsonNode value) {
        if (!value.hasNonNull("entryId")) return Optional.empty();
        return Optional.of(new Work(string(value, "entryId"), string(value, "screeningId"), string(value, "buyerId"),
                string(value, "status"), instant(value, "admittedAt"), string(value, "reservationId"),
                value.path("cancelRequested").asBoolean()));
    }

    private static DefaultRedisScript<String> script(String file) {
        var script = new DefaultRedisScript<String>();
        script.setLocation(new ClassPathResource("redis/admission/" + file));
        script.setResultType(String.class);
        return script;
    }

    private static String requireReply(String reply) {
        if (reply == null) throw new DataRetrievalFailureException("Redis 입장 처리 결과가 없습니다");
        return reply;
    }

    private static String string(JsonNode value, String name) {
        return value.hasNonNull(name) ? value.path(name).asText() : null;
    }

    private static Instant instant(JsonNode value, String name) {
        String millis = string(value, name);
        return millis == null ? null : Instant.ofEpochMilli(Long.parseLong(millis));
    }

    private static String millis(Instant value) {
        return Long.toString(value.toEpochMilli());
    }

    private static String digest(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
