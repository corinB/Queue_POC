package com.example.ticketing.payments.approval.application;

import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;

import java.time.Instant;

public record PaymentWork(Request request, String approvalKey, Status status, Instant publicationAttemptAt,
                          Instant firstSentAt, Instant confirmedAt, boolean temporaryFailure, Lookup lookup) {
    public PaymentWork(Request request, String approvalKey) {
        this(request, approvalKey, Status.ACCEPTED, null, null, null, false, new Lookup(0, 0, null, null));
    }

    public PaymentWork status(Status next) {
        return new PaymentWork(request, approvalKey, next, publicationAttemptAt, firstSentAt, confirmedAt, temporaryFailure, lookup);
    }

    public PaymentWork publicationAttemptAt(Instant at) {
        return new PaymentWork(request, approvalKey, status, at, firstSentAt, confirmedAt, temporaryFailure, lookup);
    }

    public PaymentWork sentAt(Instant at, boolean transientFailure) {
        Status next = request.kind() == Kind.APPROVAL ? Status.CONFIRMING_PAYMENT : Status.CONFIRMING_REFUND;
        return new PaymentWork(request, approvalKey, next, publicationAttemptAt, at, confirmedAt, transientFailure, lookup);
    }

    public PaymentWork confirmed(Status next, Instant at) {
        return new PaymentWork(request, approvalKey, next, publicationAttemptAt, firstSentAt, at, false, lookup);
    }

    public PaymentWork withoutRetry() {
        return new PaymentWork(request, approvalKey, status, publicationAttemptAt, firstSentAt, confirmedAt, false, lookup);
    }

    public PaymentWork lookedUp(Instant at, PgGateway.Status result) {
        boolean inconclusive = result == PgGateway.Status.MISSING;
        var updated = new Lookup(lookup.actualLookupCount + 1,
                lookup.inconclusiveLookupCount + (inconclusive ? 1 : 0), at, result.name());
        return new PaymentWork(request, approvalKey, status, publicationAttemptAt, firstSentAt, confirmedAt, temporaryFailure, updated);
    }

    public ApprovalTransaction approval() {
        return new ApprovalTransaction(request.orderId(), request.pgPaymentKey(), approvalKey, request.amountInWon());
    }

    public RefundTransaction refund() {
        return new RefundTransaction(request.orderId(), request.pgPaymentKey(), request.id(), request.amountInWon());
    }

    public enum Kind {
        APPROVAL, REFUND;

        public String key(String id) {
            return name() + ":" + id;
        }
    }

    public enum Status {
        ACCEPTED, NOT_SENT, CONFIRMING_TRANSMISSION, CONFIRMING_PAYMENT, CONFIRMING_REFUND, UNKNOWN, APPROVED, DECLINED;

        public boolean isFinal() {
            return this == NOT_SENT || this == APPROVED || this == DECLINED;
        }
    }

    public record Request(Kind kind, String orderId, String id, String pgPaymentKey, long amountInWon,
                          Instant acceptedAt, Instant cutoff) {
        public boolean sameInput(Request other) {
            return kind == other.kind && orderId.equals(other.orderId) && id.equals(other.id)
                    && pgPaymentKey.equals(other.pgPaymentKey) && amountInWon == other.amountInWon
                    && cutoff.equals(other.cutoff) && (kind == Kind.APPROVAL || acceptedAt.equals(other.acceptedAt));
        }

        public String key() {
            return kind.key(id);
        }
    }

    public record Lookup(long actualLookupCount, long inconclusiveLookupCount, Instant lastLookupAt, String lastLookupReason) {
    }
}
