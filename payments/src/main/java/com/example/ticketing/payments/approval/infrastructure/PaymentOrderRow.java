package com.example.ticketing.payments.approval.infrastructure;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "payment_order")
class PaymentOrderRow {
    @Id
    @Column(name = "order_id", columnDefinition = "text")
    String orderId;

    @Column(name = "approval_key", nullable = false, columnDefinition = "text")
    String approvalKey;

    @Column(nullable = false, columnDefinition = "text")
    String snapshot;

    protected PaymentOrderRow() {
    }
}
