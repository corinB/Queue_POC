package com.example.ticketing.availability.reservation.application;

import java.time.Instant;
import java.util.Optional;

public interface PurchasePayments {
    void submitApproval(String orderId, String attemptId, ApprovalInput input);

    Optional<ApprovalResult> submitAndReadApproval(String orderId, String attemptId, ApprovalInput input);

    Optional<ApprovalResult> approval(String orderId, String attemptId);

    void submitRefund(String orderId, String refundId, RefundInput input);

    Optional<RefundResult> refund(String orderId, String refundId);

    record ApprovalInput(String pgPaymentKey, int amountInWon, Instant purchaseDeadline, boolean stopIfAbsent) {
    }

    record ApprovalResult(String orderId, String attemptId, String pgPaymentKey, int amountInWon,
                          String status, Instant firstSentAt) {
    }

    record RefundInput(String pgPaymentKey, int amountInWon, Instant acceptedAt, Instant refundCutoff) {
    }

    record RefundResult(String orderId, String refundId, String pgPaymentKey, int amountInWon, String status) {
    }
}
