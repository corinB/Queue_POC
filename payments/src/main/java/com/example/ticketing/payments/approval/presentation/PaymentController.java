package com.example.ticketing.payments.approval.presentation;

import com.example.ticketing.payments.approval.application.PaymentWork;
import com.example.ticketing.payments.approval.application.PaymentWorkStore;
import com.example.ticketing.payments.approval.application.PaymentWorker;
import org.springframework.beans.factory.annotation.Value;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.example.ticketing.payments.approval.application.PaymentWork.Kind.APPROVAL;
import static com.example.ticketing.payments.approval.application.PaymentWork.Kind.REFUND;

@RestController
public class PaymentController {
    private static final String INTERNAL = "/internal/v1/payments/{orderId}";
    private static final String APPROVAL_PATH = INTERNAL + "/approval-attempts/{attemptId}";
    private static final String REFUND_PATH = INTERNAL + "/refunds/{refundId}";
    private final PaymentWorkStore store;
    private final PaymentWorker worker;
    private final Clock clock;
    private final boolean inlineApproval;

    public PaymentController(PaymentWorkStore store, PaymentWorker worker, Clock clock,
                             @Value("${payments.approval.mode:legacy}") String approvalMode) {
        this.store = store;
        this.worker = worker;
        this.clock = clock;
        this.inlineApproval = "inline".equals(approvalMode);
    }

    @PutMapping(APPROVAL_PATH)
    public ResponseEntity<Map<String, Object>> approve(@PathVariable("orderId") @NotBlank String orderId,
            @PathVariable("attemptId") @NotBlank String attemptId, @Valid @RequestBody ApprovalInput input) {
        Instant now = clock.instant();
        var request = new PaymentWork.Request(APPROVAL, orderId, attemptId, input.pgPaymentKey(), input.amountInWon(),
                now, Instant.parse(input.purchaseDeadline()));
        boolean stopIfAbsent = Boolean.TRUE.equals(input.stopIfAbsent());
        var accepted = store.accept(request, now, stopIfAbsent);
        if (inlineApproval) {
            PaymentWork work = accepted.work();
            if (!stopIfAbsent && work.status() == PaymentWork.Status.ACCEPTED) {
                worker.tryStartApproval(orderId, attemptId);
            }
            if (!work.status().isFinal()) {
                work = store.find(APPROVAL, orderId, attemptId).orElseThrow(PaymentWorkStore.NotFound::new);
            }
            return work.status().isFinal() ? ResponseEntity.ok(view(work))
                    : ResponseEntity.accepted().location(location(APPROVAL_PATH, orderId, attemptId)).body(view(work));
        }
        return accepted.created() && !accepted.work().status().isFinal()
                ? ResponseEntity.accepted().location(location(APPROVAL_PATH, orderId, attemptId)).body(view(accepted.work()))
                : ResponseEntity.ok(view(accepted.work()));
    }

    @GetMapping(APPROVAL_PATH)
    public Map<String, Object> getApproval(@PathVariable("orderId") String orderId, @PathVariable("attemptId") String attemptId) {
        return view(store.find(APPROVAL, orderId, attemptId).orElseThrow(PaymentWorkStore.NotFound::new));
    }

    @PutMapping(REFUND_PATH)
    public ResponseEntity<Map<String, Object>> refund(@PathVariable("orderId") @NotBlank String orderId,
            @PathVariable("refundId") @NotBlank String refundId, @Valid @RequestBody RefundInput input) {
        var request = new PaymentWork.Request(REFUND, orderId, refundId, input.pgPaymentKey(), input.amountInWon(),
                Instant.parse(input.acceptedAt()), Instant.parse(input.refundCutoff()));
        PaymentWork work = store.accept(request, clock.instant(), false).work();
        return work.status().isFinal() ? ResponseEntity.ok(view(work))
                : ResponseEntity.accepted().location(location(REFUND_PATH, orderId, refundId)).body(view(work));
    }

    @GetMapping(REFUND_PATH)
    public Map<String, Object> getRefund(@PathVariable("orderId") String orderId, @PathVariable("refundId") String refundId) {
        return view(store.find(REFUND, orderId, refundId).orElseThrow(PaymentWorkStore.NotFound::new));
    }

    @GetMapping("/ops/v1/payments/{orderId}")
    public ResponseEntity<?> getOpsPayment(@PathVariable("orderId") String orderId, HttpServletRequest request) throws UnknownHostException {
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "로컬 운영자 요청만 허용합니다");
        }
        var work = store.findAll(orderId).orElseThrow(PaymentWorkStore.NotFound::new);
        return ResponseEntity.ok(Map.of("orderId", orderId, "observedAt", clock.instant().toString(),
                "attempts", work.stream().filter(item -> item.request().kind() == APPROVAL).map(this::opsView).toList(),
                "refunds", work.stream().filter(item -> item.request().kind() == REFUND).map(this::opsView).toList()));
    }

    private Map<String, Object> view(PaymentWork work) {
        var request = work.request();
        var body = new LinkedHashMap<String, Object>();
        body.put("orderId", request.orderId());
        body.put(request.kind() == APPROVAL ? "attemptId" : "refundId", request.id());
        body.put("pgPaymentKey", request.pgPaymentKey());
        body.put("amountInWon", request.amountInWon());
        body.put("observedAt", clock.instant().toString());
        body.put("status", work.status());
        putIfPresent(body, "confirmedAt", work.confirmedAt());
        if (request.kind() == APPROVAL) {
            body.put("approvalKey", work.approvalKey());
            putIfPresent(body, "firstSentAt", work.firstSentAt());
        }
        return body;
    }

    private Map<String, Object> opsView(PaymentWork work) {
        var body = new LinkedHashMap<String, Object>();
        body.put("workId", work.request().id());
        body.put("pgPaymentKey", work.request().pgPaymentKey());
        body.put("status", work.status());
        body.put("actualLookupCount", work.lookup().actualLookupCount());
        body.put("inconclusiveLookupCount", work.lookup().inconclusiveLookupCount());
        putIfPresent(body, "lastLookupAt", work.lookup().lastLookupAt());
        putIfPresent(body, "lastLookupReason", work.lookup().lastLookupReason());
        putIfPresent(body, "firstSentAt", work.firstSentAt());
        putIfPresent(body, "confirmedAt", work.confirmedAt());
        return body;
    }

    private static void putIfPresent(Map<String, Object> body, String name, Object value) {
        if (value != null) {
            body.put(name, value instanceof Instant instant ? instant.toString() : value);
        }
    }

    private static URI location(String path, String orderId, String operationId) {
        return UriComponentsBuilder.fromPath(path).encode().buildAndExpand(orderId, operationId).toUri();
    }

    @ExceptionHandler(PaymentWorkStore.Conflict.class)
    ResponseEntity<Map<String, String>> conflict(PaymentWorkStore.Conflict exception) {
        return error(HttpStatus.CONFLICT, "CONFLICT", exception.getMessage());
    }

    @ExceptionHandler(PaymentWorkStore.NotFound.class)
    ResponseEntity<Map<String, String>> notFound(PaymentWorkStore.NotFound exception) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", exception.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeParseException.class, HttpMessageNotReadableException.class,
            MethodArgumentNotValidException.class, HandlerMethodValidationException.class})
    ResponseEntity<Map<String, String>> badRequest() {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "결제 요청의 값 또는 형식이 올바르지 않습니다");
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Map<String, String>> unavailable() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE", "결제 저장소를 사용할 수 없습니다");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message));
    }

    public record ApprovalInput(@NotBlank String pgPaymentKey, @Positive long amountInWon,
                                @NotBlank @Pattern(regexp = ".+Z") String purchaseDeadline, Boolean stopIfAbsent) {
    }

    public record RefundInput(@NotBlank String pgPaymentKey, @Positive long amountInWon,
                              @NotBlank @Pattern(regexp = ".+Z") String acceptedAt,
                              @NotBlank @Pattern(regexp = ".+Z") String refundCutoff) {
    }
}
