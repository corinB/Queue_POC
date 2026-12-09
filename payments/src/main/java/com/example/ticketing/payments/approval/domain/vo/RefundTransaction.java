package com.example.ticketing.payments.approval.domain.vo;

public record RefundTransaction(String orderId, String pgPaymentKey, String refundId, long amountInWon) {
}
