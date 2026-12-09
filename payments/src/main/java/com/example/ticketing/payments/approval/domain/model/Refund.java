package com.example.ticketing.payments.approval.domain.model;

import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;
import com.example.ticketing.payments.approval.domain.vo.TransactionConfirmation;
import com.example.ticketing.payments.approval.domain.vo.TransmissionEvidence;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

public final class Refund {
    private final RefundTransaction transaction;
    private final Instant acceptedAt;
    private final TransactionProgress progress = new TransactionProgress();
    private TransmissionEvidence.Status transmission = TransmissionEvidence.Status.NOT_SENT;

    Refund(RefundTransaction transaction, Instant acceptedAt) {
        this.transaction = transaction;
        this.acceptedAt = acceptedAt;
    }

    static Refund restore(Payment.RefundSnapshot snapshot) {
        Refund refund = new Refund(snapshot.transaction(), snapshot.acceptedAt());
        refund.transmission = snapshot.transmission();
        refund.progress.restore(snapshot.progress());
        return refund;
    }

    Payment.RefundSnapshot snapshot() {
        return new Payment.RefundSnapshot(transaction, acceptedAt, transmission, progress.snapshot());
    }

    public Status status() {
        return switch (progress.status()) {
            case IN_PROGRESS -> Status.IN_PROGRESS;
            case UNRESOLVED -> Status.UNRESOLVED;
            case APPROVED -> Status.APPROVED;
            case DECLINED -> Status.DECLINED;
        };
    }

    public RefundTransaction transaction() {
        return transaction;
    }

    public Instant acceptedAt() {
        return acceptedAt;
    }

    public boolean canDispatch() {
        return transmission == TransmissionEvidence.Status.NOT_SENT;
    }

    public Optional<TransactionConfirmation> confirmation() {
        return progress.confirmation();
    }

    boolean recordDispatch(TransmissionEvidence.Status evidence) {
        Objects.requireNonNull(evidence, "환불 전송 여부는 필수입니다");
        if (transmission == TransmissionEvidence.Status.SENT) {
            return false;
        }
        transmission = evidence;
        return true;
    }

    Payment.Update confirm(ReconciliationResult result) {
        Objects.requireNonNull(result, "환불 응답은 필수입니다");
        if (result.isDecisive()) {
            transmission = TransmissionEvidence.Status.SENT;
        }
        return progress.confirm(result);
    }

    Payment.Update reconcile(ReconciliationResult result) {
        Objects.requireNonNull(result, "환불 대사 결과는 필수입니다");
        if (result.isDecisive()) {
            transmission = TransmissionEvidence.Status.SENT;
        }
        if (transmission != TransmissionEvidence.Status.SENT) {
            return Payment.Update.UNCHANGED;
        }
        return progress.reconcile(result);
    }

    boolean recordResend() {
        return progress.recordResend();
    }

    boolean canResend() {
        return progress.canResend();
    }

    public enum Status {
        IN_PROGRESS, UNRESOLVED, APPROVED, DECLINED
    }
}
