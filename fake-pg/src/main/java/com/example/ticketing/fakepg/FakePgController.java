package com.example.ticketing.fakepg;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

@RestController
final class FakePgController {
    private static final String TRANSACTION = "/internal/v1/transactions/{pgPaymentKey}";
    private static final String APPROVAL = TRANSACTION + "/approvals/{approvalKey}";
    private static final String REFUND = TRANSACTION + "/refunds/{refundId}";

    private final FakePgTransactions transactions = new FakePgTransactions();

    @PostMapping("/mock/v1/authentications")
    ResponseEntity<FakePgTransactions.Transaction> authenticate(
            @RequestHeader(name = "X-Buyer-Id", required = false) String buyerId,
            @RequestHeader(name = "Idempotency-Key", required = false) String requestKey,
            @Valid @RequestBody OrderInput input) {
        var authentication = transactions.authenticate(buyerId, requestKey, toOrder(input.orderId(), input.amountInWon()));
        return ResponseEntity.status(authentication.created() ? 201 : 200).body(authentication.transaction());
    }

    @GetMapping(TRANSACTION)
    FakePgTransactions.Transaction transaction(@PathVariable("pgPaymentKey") String pgPaymentKey) {
        return transactions.transaction(pgPaymentKey);
    }

    @PutMapping(APPROVAL)
    FakePgTransactions.Approval approve(
            @PathVariable("pgPaymentKey") String pgPaymentKey,
            @PathVariable("approvalKey") String approvalKey,
            @Valid @RequestBody OrderInput input) {
        return transactions.approve(pgPaymentKey, approvalKey, toOrder(input.orderId(), input.amountInWon()));
    }

    @GetMapping(APPROVAL)
    FakePgTransactions.Approval approval(
            @PathVariable("pgPaymentKey") String pgPaymentKey,
            @PathVariable("approvalKey") String approvalKey) {
        return transactions.approval(pgPaymentKey, approvalKey);
    }

    @PutMapping(REFUND)
    FakePgTransactions.Refund refund(
            @PathVariable("pgPaymentKey") String pgPaymentKey,
            @PathVariable("refundId") String refundId,
            @Valid @RequestBody RefundInput input) {
        return transactions.refund(pgPaymentKey, refundId, input.approvalKey(),
                toOrder(input.orderId(), input.amountInWon()));
    }

    @GetMapping(REFUND)
    FakePgTransactions.Refund refund(
            @PathVariable("pgPaymentKey") String pgPaymentKey,
            @PathVariable("refundId") String refundId) {
        return transactions.refund(pgPaymentKey, refundId);
    }

    @ExceptionHandler(FakePgTransactions.Failure.class)
    ResponseEntity<ErrorBody> error(FakePgTransactions.Failure failure) {
        return ResponseEntity.status(failure.status()).body(new ErrorBody(failure.code(), failure.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    ResponseEntity<ErrorBody> invalidBody() {
        return error(FakePgTransactions.invalid());
    }

    private static FakePgTransactions.Order toOrder(String orderId, BigDecimal amountInWon) {
        try {
            return new FakePgTransactions.Order(orderId, amountInWon.longValueExact());
        } catch (ArithmeticException exception) {
            throw FakePgTransactions.invalid();
        }
    }

    record OrderInput(@NotBlank String orderId, @NotNull @Positive BigDecimal amountInWon) {}

    record RefundInput(@NotBlank String orderId, @NotBlank String approvalKey,
                       @NotNull @Positive BigDecimal amountInWon) {}

    record ErrorBody(String code, String message) {}
}
