package com.example.ticketing.payments.approval.domain.model;

import com.example.ticketing.payments.approval.domain.vo.ApprovalTransaction;
import com.example.ticketing.payments.approval.domain.vo.ReconciliationResult;
import com.example.ticketing.payments.approval.domain.vo.RefundTransaction;
import com.example.ticketing.payments.approval.domain.vo.TransactionConfirmation;
import com.example.ticketing.payments.approval.domain.vo.TransmissionEvidence;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public final class Payment {
    private final String orderId;
    private final long amountInWon;
    private final Instant purchaseDeadline;

    private String pgPaymentKey;
    private ApprovalTransaction approvalTransaction;
    private Instant clickedAt;
    private Instant firstSentAt;
    private Status dispatchStatus = Status.AWAITING_AUTHENTICATION;
    private final TransactionProgress approvalProgress = new TransactionProgress();
    private final Map<String, Refund> refunds = new LinkedHashMap<>();

    public Payment(String orderId, long amountInWon, Instant purchaseDeadline) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("주문 ID는 필수입니다");
        }
        if (amountInWon <= 0) {
            throw new IllegalArgumentException("주문 금액은 양의 원화 금액이어야 합니다");
        }
        this.orderId = orderId;
        this.amountInWon = amountInWon;
        this.purchaseDeadline = Objects.requireNonNull(purchaseDeadline, "구매 기한은 필수입니다");
    }

    public Status status() {
        if (firstSentAt == null) {
            return dispatchStatus;
        }
        return switch (approvalProgress.status()) {
            case IN_PROGRESS -> Status.IN_PROGRESS;
            case UNRESOLVED -> Status.UNRESOLVED;
            case APPROVED -> Status.APPROVED;
            case DECLINED -> Status.DECLINED;
        };
    }

    public static Payment restore(Snapshot snapshot) {
        Payment payment = new Payment(snapshot.orderId(), snapshot.amountInWon(), snapshot.purchaseDeadline());
        payment.pgPaymentKey = snapshot.pgPaymentKey();
        payment.approvalTransaction = snapshot.approvalTransaction();
        payment.clickedAt = snapshot.clickedAt();
        payment.firstSentAt = snapshot.firstSentAt();
        payment.dispatchStatus = snapshot.dispatchStatus();
        payment.approvalProgress.restore(snapshot.approvalProgress());
        for (RefundSnapshot savedRefund : snapshot.refunds()) {
            Refund refund = Refund.restore(savedRefund);
            payment.refunds.put(refund.transaction().refundId(), refund);
        }
        return payment;
    }

    public Snapshot snapshot() {
        return new Snapshot(orderId, amountInWon, purchaseDeadline, pgPaymentKey, approvalTransaction, clickedAt,
                firstSentAt, dispatchStatus, approvalProgress.snapshot(),
                refunds.values().stream().map(Refund::snapshot).toList());
    }

    public boolean authenticate(String orderId, String pgPaymentKey, long amountInWon) {
        if (!orderMatches(orderId, amountInWon) || pgPaymentKey == null || pgPaymentKey.isBlank()) {
            return false;
        }
        if (dispatchStatus != Status.AWAITING_AUTHENTICATION) {
            return pgPaymentKey.equals(this.pgPaymentKey);
        }

        this.pgPaymentKey = pgPaymentKey;
        dispatchStatus = Status.AUTHENTICATED;
        return true;
    }

    public boolean prepareApproval(ApprovalTransaction transaction, boolean fullyHeld, Instant clickedAt) {
        Objects.requireNonNull(transaction, "승인 거래는 필수입니다");
        Objects.requireNonNull(clickedAt, "구매 요청 시각은 필수입니다");
        if (dispatchStatus != Status.AUTHENTICATED && dispatchStatus != Status.NOT_SENT) {
            return false;
        }
        if (!fullyHeld || !clickedAt.isBefore(purchaseDeadline) || !matchesAuthentication(transaction)) {
            return false;
        }
        if (approvalTransaction != null && !approvalTransaction.equals(transaction)) {
            return false;
        }

        approvalTransaction = transaction;
        this.clickedAt = clickedAt;
        dispatchStatus = Status.PREPARED;
        return true;
    }

    public boolean canDispatchApproval(Instant now) {
        Objects.requireNonNull(now, "전송 판단 시각은 필수입니다");
        return dispatchStatus == Status.PREPARED && isWithinDispatchWindow(now);
    }

    public boolean recordDispatch(ApprovalTransaction transaction, TransmissionEvidence evidence) {
        Objects.requireNonNull(evidence, "전송 근거는 필수입니다");
        if (!matchesApproval(transaction)
                || (dispatchStatus != Status.PREPARED && dispatchStatus != Status.TRANSMISSION_UNKNOWN)) {
            return false;
        }
        if (evidence.status() == TransmissionEvidence.Status.SENT && !isWithinDispatchWindow(evidence.sentAt())) {
            return false;
        }

        switch (evidence.status()) {
            case NOT_SENT -> dispatchStatus = Status.NOT_SENT;
            case UNKNOWN -> dispatchStatus = Status.TRANSMISSION_UNKNOWN;
            case SENT -> {
                firstSentAt = evidence.sentAt();
                dispatchStatus = Status.IN_PROGRESS;
            }
        }
        return true;
    }

    public Optional<Instant> firstSentAt() {
        return Optional.ofNullable(firstSentAt);
    }

    public Optional<ApprovalTransaction> approvalTransaction() {
        return Optional.ofNullable(approvalTransaction);
    }

    public Update confirmApproval(ApprovalTransaction transaction, ReconciliationResult result) {
        Objects.requireNonNull(result, "승인 응답은 필수입니다");
        if (!matchesApproval(transaction) || firstSentAt == null) {
            return Update.CONFLICT;
        }
        return approvalProgress.confirm(result);
    }

    public Update reconcileApproval(ApprovalTransaction transaction, ReconciliationResult result) {
        Objects.requireNonNull(result, "승인 대사 결과는 필수입니다");
        if (!matchesApproval(transaction)) {
            return Update.CONFLICT;
        }
        if (dispatchStatus == Status.TRANSMISSION_UNKNOWN && !result.isDecisive()) {
            return Update.UNCHANGED;
        }
        return firstSentAt == null ? Update.CONFLICT : approvalProgress.reconcile(result);
    }

    public boolean canResendApproval(ApprovalTransaction transaction) {
        return matchesApproval(transaction) && approvalProgress.canResend();
    }

    public boolean recordApprovalResend(ApprovalTransaction transaction) {
        return matchesApproval(transaction) && approvalProgress.recordResend();
    }

    public Optional<TransactionConfirmation> approvalConfirmation() {
        return approvalProgress.confirmation();
    }

    public Optional<Refund> requestFullRefund(RefundTransaction transaction, Instant acceptedAt,
                                              Instant refundCutoff, boolean ticketsIssued) {
        Objects.requireNonNull(transaction, "환불 거래는 필수입니다");
        if (!matchesFullRefund(transaction)) {
            return Optional.empty();
        }
        Refund existing = matchingRefund(transaction);
        if (existing != null) {
            return Optional.of(existing);
        }

        Objects.requireNonNull(acceptedAt, "취소 신청 접수 시각은 필수입니다");
        Objects.requireNonNull(refundCutoff, "환불 신청 마감 시각은 필수입니다");
        if (!ticketsIssued || acceptedAt.isAfter(refundCutoff)) {
            return Optional.empty();
        }
        if (refunds.values().stream().anyMatch(refund -> refund.status() != Refund.Status.DECLINED)) {
            return Optional.empty();
        }

        Refund refund = new Refund(transaction, acceptedAt);
        refunds.put(transaction.refundId(), refund);
        return Optional.of(refund);
    }

    public boolean recordRefundDispatch(RefundTransaction transaction, TransmissionEvidence.Status evidence) {
        Refund refund = matchingRefund(transaction);
        return refund != null && refund.recordDispatch(evidence);
    }

    public Update confirmRefund(RefundTransaction transaction, ReconciliationResult result) {
        Refund refund = matchingRefund(transaction);
        return refund == null ? Update.CONFLICT : refund.confirm(result);
    }

    public Update reconcileRefund(RefundTransaction transaction, ReconciliationResult result) {
        Refund refund = matchingRefund(transaction);
        return refund == null ? Update.CONFLICT : refund.reconcile(result);
    }

    public boolean recordRefundResend(RefundTransaction transaction) {
        Refund refund = matchingRefund(transaction);
        return refund != null && refund.recordResend();
    }

    public boolean canResendRefund(RefundTransaction transaction) {
        Refund refund = matchingRefund(transaction);
        return refund != null && refund.canResend();
    }

    private boolean matchesFullRefund(RefundTransaction transaction) {
        String refundId = transaction.refundId();
        return status() == Status.APPROVED
                && orderMatches(transaction.orderId(), transaction.amountInWon())
                && pgPaymentKey.equals(transaction.pgPaymentKey())
                && refundId != null && !refundId.isBlank() && !refundId.equals(approvalTransaction.approvalKey());
    }

    private Refund matchingRefund(RefundTransaction transaction) {
        Objects.requireNonNull(transaction, "환불 거래는 필수입니다");
        Refund refund = refunds.get(transaction.refundId());
        return refund != null && refund.transaction().equals(transaction) ? refund : null;
    }

    private boolean matchesAuthentication(ApprovalTransaction transaction) {
        return orderMatches(transaction.orderId(), transaction.amountInWon())
                && pgPaymentKey.equals(transaction.pgPaymentKey())
                && transaction.approvalKey() != null && !transaction.approvalKey().isBlank();
    }

    private boolean orderMatches(String orderId, long amountInWon) {
        return this.orderId.equals(orderId) && this.amountInWon == amountInWon;
    }

    private boolean matchesApproval(ApprovalTransaction transaction) {
        return approvalTransaction != null && approvalTransaction.equals(transaction);
    }

    private boolean isWithinDispatchWindow(Instant sentAt) {
        return !sentAt.isBefore(clickedAt) && sentAt.isBefore(purchaseDeadline);
    }

    public enum Status {
        AWAITING_AUTHENTICATION, AUTHENTICATED, PREPARED, NOT_SENT, TRANSMISSION_UNKNOWN,
        IN_PROGRESS, UNRESOLVED, APPROVED, DECLINED
    }

    public enum Update {
        CONFIRMED, RESOLVED, INCONCLUSIVE, UNCHANGED, CONFLICT
    }

    public record Snapshot(String orderId, long amountInWon, Instant purchaseDeadline, String pgPaymentKey,
                           ApprovalTransaction approvalTransaction, Instant clickedAt, Instant firstSentAt,
                           Status dispatchStatus, ProgressSnapshot approvalProgress, List<RefundSnapshot> refunds) {
        public Snapshot {
            refunds = List.copyOf(refunds);
        }
    }

    public record RefundSnapshot(RefundTransaction transaction, Instant acceptedAt, TransmissionEvidence.Status transmission,
                                 ProgressSnapshot progress) {
    }

    public record ProgressSnapshot(boolean unresolved, TransactionConfirmation confirmation,
                                   boolean originalCheckedForResend, int resends) {
    }
}
