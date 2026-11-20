package com.example.ticketing.payments.approval.application;

import com.example.ticketing.payments.approval.domain.model.Payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

public interface PaymentWorkStore {
    Acceptance accept(PaymentWork.Request request, Instant now, boolean stopIfAbsent);

    Optional<PaymentWork> find(PaymentWork.Kind kind, String orderId, String id);

    Optional<List<PaymentWork>> findAll(String orderId);

    Optional<Claim> claim(Instant now, Instant leaseUntil);

    Optional<Claim> claimApproval(String orderId, String attemptId, Instant now, Instant leaseUntil);

    Optional<PaymentWork> change(Claim claim, BiFunction<Payment, PaymentWork, PaymentWork> update);

    void release(Claim claim, Instant nextCheckAt);

    record Acceptance(PaymentWork work, boolean created) {
    }

    record Claim(PaymentWork work, String token) {
    }

    class Conflict extends RuntimeException {
        public Conflict() {
            super("같은 결제 작업의 내용이 다르거나 다른 결제 작업이 진행 중입니다");
        }
    }

    class NotFound extends RuntimeException {
        public NotFound() {
            super("해당 결제 작업을 찾을 수 없습니다");
        }
    }
}
