package com.example.ticketing.payments.approval.domain.model;

import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.TransactionConfirmation;

import java.util.Optional;

final class TransactionProgress {
    private static final int MAX_RESENDS = 3;

    private boolean unresolved;
    private TransactionConfirmation confirmation;
    private boolean originalCheckedForResend;
    private int resends;

    Payment.ProgressSnapshot snapshot() {
        return new Payment.ProgressSnapshot(unresolved, confirmation, originalCheckedForResend, resends);
    }

    void restore(Payment.ProgressSnapshot snapshot) {
        unresolved = snapshot.unresolved();
        confirmation = snapshot.confirmation();
        originalCheckedForResend = snapshot.originalCheckedForResend();
        resends = snapshot.resends();
    }

    Payment.Update confirm(ReconciliationResult result) {
        if (!result.isDecisive()) {
            return Payment.Update.CONFLICT;
        }
        return apply(result, TransactionConfirmation.Source.RESPONSE);
    }

    Payment.Update reconcile(ReconciliationResult result) {
        return apply(result, TransactionConfirmation.Source.RECONCILIATION);
    }

    private Payment.Update apply(ReconciliationResult result, TransactionConfirmation.Source source) {
        if (confirmation != null) {
            return result.isDecisive() && result != confirmation.result()
                    ? Payment.Update.CONFLICT : Payment.Update.UNCHANGED;
        }
        if (!result.isDecisive()) {
            unresolved = true;
            originalCheckedForResend = result == ReconciliationResult.RETRYABLE_INCONCLUSIVE;
            return Payment.Update.INCONCLUSIVE;
        }

        confirmation = new TransactionConfirmation(result, source, unresolved);
        return unresolved ? Payment.Update.RESOLVED : Payment.Update.CONFIRMED;
    }

    Status status() {
        if (confirmation != null) {
            return confirmation.result() == ReconciliationResult.APPROVED ? Status.APPROVED : Status.DECLINED;
        }
        return unresolved ? Status.UNRESOLVED : Status.IN_PROGRESS;
    }

    Optional<TransactionConfirmation> confirmation() {
        return Optional.ofNullable(confirmation);
    }

    boolean canResend() {
        return confirmation == null && originalCheckedForResend && resends < MAX_RESENDS;
    }

    boolean recordResend() {
        if (!canResend()) {
            return false;
        }
        originalCheckedForResend = false;
        resends++;
        return true;
    }

    enum Status {
        IN_PROGRESS, UNRESOLVED, APPROVED, DECLINED
    }
}
