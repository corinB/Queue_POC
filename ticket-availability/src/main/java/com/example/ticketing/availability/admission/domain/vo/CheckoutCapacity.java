package com.example.ticketing.availability.admission.domain.vo;

public record CheckoutCapacity(int value) {
    public CheckoutCapacity {
        if (value < 1) {
            throw new IllegalArgumentException("동시 결제 정원 값은 1 이상이어야 합니다");
        }
    }
}
