package com.example.ticketing.payments.approval.infrastructure;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "payment_receipt")
class PaymentReceiptRow {
    @Id
    @Column(name = "work_key", columnDefinition = "text")
    String key;

    @Column(name = "order_id", nullable = false, columnDefinition = "text")
    String orderId;

    @Column(nullable = false, columnDefinition = "text")
    String kind;

    @Column(nullable = false, columnDefinition = "text")
    String payload;

    @Column(name = "ready_at")
    Instant readyAt;

    @Column(name = "lease_until")
    Instant leaseUntil;

    @Column(name = "lease_token", columnDefinition = "text")
    String leaseToken;

    protected PaymentReceiptRow() {
    }
}
