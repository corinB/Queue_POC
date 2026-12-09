package com.example.ticketing.availability.admission.domain.vo;

public record WaitingLimit(int value) {
    public WaitingLimit {
        if (value < 1) {
            throw new IllegalArgumentException("대기 한도 값은 1 이상이어야 합니다");
        }
    }
}
