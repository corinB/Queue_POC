package com.example.ticketing.fakepg;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class FakePgTransactions {
    private final Map<AuthenticationKey, Transaction> authentications = new HashMap<>();
    private final Map<String, Transaction> transactions = new HashMap<>();
    private final Map<String, Approval> approvals = new HashMap<>();
    private final Map<String, Refund> refunds = new HashMap<>();
    private final Map<String, Refund> refundsByApproval = new HashMap<>();

    synchronized Authentication authenticate(String buyerId, String requestKey, Order order) {
        if (buyerId == null || buyerId.isBlank()) {
            throw new Failure(403, "BUYER_REQUIRED", "구매자 식별자가 필요합니다.");
        }
        requireIdentifier(requestKey);
        var key = new AuthenticationKey(buyerId, requestKey);
        Transaction existing = authentications.get(key);
        if (existing != null) {
            requireSameOrder(existing, order);
            return new Authentication(false, existing);
        }
        var transaction = new Transaction(UUID.randomUUID().toString(), order.orderId(), order.amountInWon(), Instant.now());
        authentications.put(key, transaction);
        transactions.put(transaction.pgPaymentKey(), transaction);
        return new Authentication(true, transaction);
    }

    synchronized Transaction transaction(String pgPaymentKey) {
        Transaction transaction = transactions.get(pgPaymentKey);
        if (transaction == null) {
            throw missing();
        }
        return transaction;
    }

    synchronized Approval approve(String pgPaymentKey, String approvalKey, Order order) {
        requireIdentifier(approvalKey);
        Approval existing = approvals.get(approvalKey);
        if (existing != null) {
            if (!existing.pgPaymentKey().equals(pgPaymentKey) || !existing.order().equals(order)) {
                throw conflict();
            }
            return existing;
        }
        requireSameOrder(transaction(pgPaymentKey), order);
        var approval = new Approval(pgPaymentKey, approvalKey, order.orderId(), order.amountInWon(),
                Decision.APPROVED, Instant.now());
        approvals.put(approvalKey, approval);
        return approval;
    }

    synchronized Approval approval(String pgPaymentKey, String approvalKey) {
        Approval approval = approvals.get(approvalKey);
        if (approval == null || !approval.pgPaymentKey().equals(pgPaymentKey)) {
            throw missing();
        }
        return approval;
    }

    synchronized Refund refund(String pgPaymentKey, String refundId, String approvalKey, Order order) {
        requireIdentifier(refundId);
        requireIdentifier(approvalKey);
        Refund existing = refunds.get(refundId);
        if (existing != null) {
            if (!existing.pgPaymentKey().equals(pgPaymentKey) || !existing.approvalKey().equals(approvalKey)
                    || !existing.order().equals(order)) {
                throw conflict();
            }
            return existing;
        }
        transaction(pgPaymentKey);
        Approval approval = approvals.get(approvalKey);
        if (approval == null) {
            throw missing();
        }
        if (!approval.pgPaymentKey().equals(pgPaymentKey)
                || approval.status() != Decision.APPROVED || !approval.order().equals(order)) {
            throw conflict();
        }
        if (refundsByApproval.containsKey(approvalKey)) {
            throw new Failure(409, "ALREADY_REFUNDED", "이미 전액 환불된 승인입니다.");
        }
        var refund = new Refund(pgPaymentKey, refundId, order.orderId(), approvalKey, order.amountInWon(),
                Decision.APPROVED, Instant.now());
        refunds.put(refundId, refund);
        refundsByApproval.put(approvalKey, refund);
        return refund;
    }

    synchronized Refund refund(String pgPaymentKey, String refundId) {
        Refund refund = refunds.get(refundId);
        if (refund == null || !refund.pgPaymentKey().equals(pgPaymentKey)) {
            throw missing();
        }
        return refund;
    }

    private static void requireSameOrder(Transaction transaction, Order order) {
        if (!transaction.orderId().equals(order.orderId()) || transaction.amountInWon() != order.amountInWon()) {
            throw conflict();
        }
    }

    private static void requireIdentifier(String value) {
        if (value == null || value.isBlank()) {
            throw invalid();
        }
    }

    static Failure invalid() {
        return new Failure(400, "INVALID_REQUEST", "필수 식별자와 양의 원화 정수 금액을 확인하세요.");
    }

    private static Failure conflict() {
        return new Failure(409, "IDEMPOTENCY_CONFLICT", "요청 키, 원거래, 주문 또는 금액이 기존 기록과 다릅니다.");
    }

    private static Failure missing() {
        return new Failure(404, "PG_TRANSACTION_NOT_FOUND", "요청한 PG 거래 기록이 없습니다.");
    }

    record Order(String orderId, long amountInWon) {
        Order {
            requireIdentifier(orderId);
            if (amountInWon < 1) {
                throw invalid();
            }
        }
    }

    private record AuthenticationKey(String buyerId, String requestKey) {}

    record Authentication(boolean created, Transaction transaction) {}

    record Transaction(String pgPaymentKey, String orderId, long amountInWon, Instant authenticatedAt) {}

    record Approval(String pgPaymentKey, String approvalKey, String orderId, long amountInWon,
                    Decision status, Instant decidedAt) {
        Order order() {
            return new Order(orderId, amountInWon);
        }
    }

    record Refund(String pgPaymentKey, String refundId, String orderId, String approvalKey,
                  long amountInWon, Decision status, Instant decidedAt) {
        Order order() {
            return new Order(orderId, amountInWon);
        }
    }

    enum Decision {
        APPROVED,
        DECLINED
    }

    static final class Failure extends RuntimeException {
        private final int status;
        private final String code;

        Failure(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        int status() {
            return status;
        }

        String code() {
            return code;
        }
    }
}
