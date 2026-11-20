package com.example.ticketing.booking.admission.presentation;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

import com.example.ticketing.booking.admission.application.AdmissionStore;
import com.example.ticketing.booking.admission.application.QueueAdmission;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QueueAdmissionController {
    private static final int DEFAULT_POLL_DELAY_MS = 5_000;
    private static final int POLL_DELAY_STEP_MS = 100;

    private final QueueAdmission admission;
    private final boolean adaptivePollHintEnabled;

    public QueueAdmissionController(QueueAdmission admission,
                                    @Value("${ticketing.admission.adaptive-poll-hint-enabled:false}")
                                    boolean adaptivePollHintEnabled) {
        this.admission = admission;
        this.adaptivePollHintEnabled = adaptivePollHintEnabled;
    }

    @PostMapping("/api/v1/screenings/{screeningId}/queue-entries")
    public ResponseEntity<?> join(@PathVariable String screeningId, @RequestHeader("X-Buyer-Id") String buyerId,
                                  @RequestHeader("Idempotency-Key") String key) {
        return guarded(() -> {
            require(buyerId, key);
            var result = admission.join(screeningId, buyerId, key);
            return switch (result.code()) {
                case "CREATED" -> ResponseEntity.created(location(result.entry().entryId()))
                        .body(joinView(result));
                case "OK" -> ResponseEntity.ok(joinView(result));
                default -> problem(result.code());
            };
        });
    }

    @GetMapping("/api/v1/queue-entries/{entryId}")
    public ResponseEntity<?> get(@PathVariable String entryId, @RequestHeader("X-Buyer-Id") String buyerId,
                                 @RequestHeader("X-Queue-Token") String token) {
        return guarded(() -> {
            require(buyerId, token);
            return result(admission.get(entryId, buyerId, token));
        });
    }

    @DeleteMapping("/api/v1/queue-entries/{entryId}")
    public ResponseEntity<?> withdraw(@PathVariable String entryId, @RequestHeader("X-Buyer-Id") String buyerId,
                                      @RequestHeader("X-Queue-Token") String token) {
        return guarded(() -> {
            require(buyerId, token);
            return result(admission.withdraw(entryId, buyerId, token));
        });
    }

    @PostMapping("/api/v1/queue-entries/{entryId}/poll")
    public ResponseEntity<?> poll(@PathVariable String entryId, @RequestHeader("X-Buyer-Id") String buyerId,
                                  @RequestHeader("X-Queue-Token") String token, @RequestHeader("Idempotency-Key") String key,
                                  @Valid @RequestBody PollInput input) {
        return guarded(() -> {
            require(buyerId, token, key);
            var value = admission.poll(entryId, buyerId, token, key, input.requestedAt());
            if ("OK".equals(value.code()) && shouldIncludeHint(value.entry())) {
                return ResponseEntity.ok(new WaitingView(value.entry(), pollDelayMs(value.entry())));
            }
            return result(value);
        });
    }

    private JoinView joinView(AdmissionStore.Result result) {
        var entry = result.entry();
        return new JoinView(result.token(),
                shouldIncludeHint(entry) ? new WaitingView(entry, DEFAULT_POLL_DELAY_MS) : entry);
    }

    private boolean shouldIncludeHint(AdmissionStore.Entry entry) {
        return adaptivePollHintEnabled && entry != null && "WAITING".equals(entry.status());
    }

    private static int pollDelayMs(AdmissionStore.Entry entry) {
        Long position = entry.position();
        if (position == null || position < 1) return DEFAULT_POLL_DELAY_MS;

        int hash = entry.entryId().hashCode();
        if (position <= 10) return delayInBand(hash, 1_000, 2_000);
        if (position <= 100) return delayInBand(hash, 2_000, 3_000);
        if (position <= 300) return delayInBand(hash, 4_000, 6_000);
        if (position <= 1_000) return delayInBand(hash, 6_000, 8_000);
        return delayInBand(hash, 8_000, 10_000);
    }

    private static int delayInBand(int hash, int minMs, int maxMs) {
        int intervalCount = (maxMs - minMs) / POLL_DELAY_STEP_MS + 1;
        return minMs + Math.floorMod(hash, intervalCount) * POLL_DELAY_STEP_MS;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class, MissingRequestHeaderException.class})
    ResponseEntity<?> invalidBody() {
        return problem("INVALID_REQUEST");
    }

    private static ResponseEntity<?> result(AdmissionStore.Result value) {
        return switch (value.code()) {
            case "OK" -> ResponseEntity.ok(value.entry());
            case "PENDING" -> ResponseEntity.accepted().location(location(value.entry().entryId())).body(value.entry());
            default -> problem(value.code());
        };
    }

    private static ResponseEntity<?> guarded(Supplier<ResponseEntity<?>> request) {
        try {
            return request.get();
        } catch (DataAccessException failure) {
            return problem("UNAVAILABLE");
        } catch (IllegalArgumentException failure) {
            return problem("INVALID_REQUEST");
        }
    }

    private static ResponseEntity<?> problem(String code) {
        int status = switch (code) {
            case "NOT_FOUND" -> 404;
            case "INVALID_TOKEN" -> 403;
            case "INVALID_REQUEST", "INVALID_REQUEST_TIME" -> 400;
            case "UNAVAILABLE" -> 503;
            default -> 409;
        };
        return ResponseEntity.status(status).body(Map.of("code", code, "message", code));
    }

    private static URI location(String entryId) {
        return URI.create("/api/v1/queue-entries/" + entryId);
    }

    private static void require(String... values) {
        for (String value : values) {
            if (value.isBlank()) {
                throw new IllegalArgumentException("Empty request header");
            }
        }
    }

    public record PollInput(@NotNull Instant requestedAt) {
    }

    public record JoinView(String queueToken, Object entry) {
    }

    private record WaitingView(@JsonUnwrapped AdmissionStore.Entry entry, int nextPollAfterMs) {
    }
}
