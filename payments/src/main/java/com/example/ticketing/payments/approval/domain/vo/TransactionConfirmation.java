package com.example.ticketing.payments.approval.domain.vo;

public record TransactionConfirmation(ReconciliationResult result, Source source, boolean resolvedUncertainty) {
    public enum Source {
        RESPONSE, RECONCILIATION
    }
}
