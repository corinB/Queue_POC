package com.example.ticketing.availability.admission.presentation;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

import com.example.ticketing.availability.admission.application.AdmissionOperations;
import com.example.ticketing.availability.admission.application.QueueAdmission;
import com.example.ticketing.availability.admission.application.QueueEntryView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "legacy", matchIfMissing = true)
public class QueueAdmissionController {
    private final QueueAdmission admission;

    @PostMapping("/api/v1/screenings/{screeningId}/queue-entries")
    public ResponseEntity<?> join(@PathVariable String screeningId, @RequestHeader("X-Buyer-Id") String buyerId,
                                  @RequestHeader("Idempotency-Key") String key) {
        return guarded(() -> {
            require(buyerId, key);
            var result = admission.join(screeningId, buyerId, key);
            return switch (result.code()) {
                case "CREATED" -> ResponseEntity.created(location(result.entry().entryId()))
                        .body(new JoinView(result.token(), result.entry()));
                case "OK" -> ResponseEntity.ok(new JoinView(result.token(), result.entry()));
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
            return result(admission.poll(entryId, buyerId, token, key, input.requestedAt()));
        });
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    ResponseEntity<?> invalidBody() {
        return problem("INVALID_REQUEST");
    }

    private static ResponseEntity<?> result(AdmissionOperations.Result value) {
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

    public record JoinView(String queueToken, QueueEntryView entry) {
    }
}
