package com.example.ticketing.payments.approval.domain.vo;

public record ApprovalTransaction(String orderId, String pgPaymentKey, String approvalKey, long amountInWon) {
}
