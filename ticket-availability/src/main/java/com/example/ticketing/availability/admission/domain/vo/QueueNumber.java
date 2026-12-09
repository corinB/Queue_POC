package com.example.ticketing.availability.admission.domain.vo;

public record QueueNumber(long value) {
    public QueueNumber {
        if (value < 1) {
            throw new IllegalArgumentException("대기번호 값은 1 이상이어야 합니다");
        }
    }
}
