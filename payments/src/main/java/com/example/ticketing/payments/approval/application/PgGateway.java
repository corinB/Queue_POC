package com.example.ticketing.payments.approval.application;

import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;

import java.time.Instant;

public interface PgGateway {
    Reply<Authentication> authentication(String pgPaymentKey);

    Reply<Decision> sendApproval(ApprovalTransaction transaction, Instant firstSendDeadline, DispatchWitness witness);

    default Reply<Decision> sendApproval(ApprovalTransaction transaction, Instant firstSendDeadline) {
        return sendApproval(transaction, firstSendDeadline, time -> true);
    }

    Reply<Decision> approval(ApprovalTransaction transaction);

    Reply<Decision> sendRefund(RefundTransaction transaction, String approvalKey, DispatchWitness witness);

    default Reply<Decision> sendRefund(RefundTransaction transaction, String approvalKey) {
        return sendRefund(transaction, approvalKey, time -> true);
    }

    Reply<Decision> refund(RefundTransaction transaction, String approvalKey);

    enum Status {
        OK, NOT_SENT, MISSING, CONFLICT, TEMPORARY, INVALID_RESPONSE
    }

    @FunctionalInterface
    interface DispatchWitness {
        boolean authorizePublication(Instant publicationAttemptAt);
    }

    record Reply<T>(Status status, T value, Instant bodyPublishedAt, boolean responseReceived) {
    }

    record Authentication(String pgPaymentKey, String orderId, long amountInWon, Instant authenticatedAt) {
    }

    record Decision(ReconciliationResult result, Instant decidedAt) {
    }
}
