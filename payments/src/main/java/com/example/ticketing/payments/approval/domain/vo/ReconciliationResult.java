package com.example.ticketing.payments.approval.domain.vo;

public enum ReconciliationResult {
    APPROVED, DECLINED, INCONCLUSIVE,
    RETRYABLE_INCONCLUSIVE; // 일시 장애 후 같은 원거래를 조회했으나 결과를 판별하지 못했다.

    public boolean isDecisive() {
        return this == APPROVED || this == DECLINED;
    }
}
