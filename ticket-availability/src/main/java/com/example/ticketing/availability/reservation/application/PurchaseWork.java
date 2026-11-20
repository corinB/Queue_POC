package com.example.ticketing.availability.reservation.application;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public record PurchaseWork(Map<String, SelectionReceipt> selections, Map<String, HoldRequest> holds,
                           Map<String, ApprovalAttempt> attempts, String pendingHoldKey,
                           String activeAttemptId, boolean restorationPending, boolean abandonmentRequested,
                           Map<String, String> refundStatuses) {
    public PurchaseWork {
        selections = new HashMap<>(selections);
        holds = new HashMap<>(holds);
        attempts = new HashMap<>(attempts);
        refundStatuses = refundStatuses == null ? new HashMap<>() : new HashMap<>(refundStatuses);
    }

    public static PurchaseWork empty() {
        return new PurchaseWork(Map.of(), Map.of(), Map.of(), null, null, false, false, Map.of());
    }

    public PurchaseWork pendingHold(String key) {
        return new PurchaseWork(selections, holds, attempts, key, activeAttemptId, restorationPending,
                abandonmentRequested, refundStatuses);
    }

    public PurchaseWork activeAttempt(String id) {
        return new PurchaseWork(selections, holds, attempts, pendingHoldKey, id, restorationPending,
                abandonmentRequested, refundStatuses);
    }

    public PurchaseWork restorationPending(boolean pending) {
        return new PurchaseWork(selections, holds, attempts, pendingHoldKey, activeAttemptId, pending,
                abandonmentRequested, refundStatuses);
    }

    public PurchaseWork requestAbandonment() {
        return new PurchaseWork(selections, holds, attempts, pendingHoldKey, activeAttemptId, restorationPending,
                true, refundStatuses);
    }

    public ApprovalAttempt activeAttempt() {
        return activeAttemptId == null ? null : attempts.get(activeAttemptId);
    }

    public record SelectionReceipt(long expectedVersion, int quantity, long selectedVersion) {
    }

    public record HoldRequest(String holdId, long selectionVersion, int quantity, String result) {
        public HoldRequest completed(String outcome) {
            return new HoldRequest(holdId, selectionVersion, quantity, outcome);
        }
    }

    public record ApprovalAttempt(String attemptId, String pgPaymentKey, String status, Instant firstSentAt,
                                  Contact contact) {
        public ApprovalAttempt(String attemptId, String pgPaymentKey, String status, Instant firstSentAt) {
            this(attemptId, pgPaymentKey, status, firstSentAt, null);
        }

        public ApprovalAttempt update(String nextStatus, Instant sentAt) {
            return new ApprovalAttempt(attemptId, pgPaymentKey, nextStatus, sentAt == null ? firstSentAt : sentAt,
                    contact);
        }

        public ApprovalAttempt withContact(Contact next) {
            return new ApprovalAttempt(attemptId, pgPaymentKey, status, firstSentAt, next);
        }
    }

    public record Contact(String token, Instant expiresAt) {
    }
}