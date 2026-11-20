package com.example.ticketing.booking.admission.domain.vo;

public record QueuePosition(int value) {
    public QueuePosition {
        if (value < 1) {
            throw new IllegalArgumentException("현재 순번 값은 1 이상이어야 합니다");
        }
    }
}
