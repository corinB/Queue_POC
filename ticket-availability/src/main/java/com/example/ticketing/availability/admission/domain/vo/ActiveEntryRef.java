package com.example.ticketing.availability.admission.domain.vo;

import java.util.Objects;

public record ActiveEntryRef(String entryId, String screeningId) {
    public ActiveEntryRef {
        Objects.requireNonNull(entryId, "신청 ID는 필수입니다");
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (entryId.isBlank() || screeningId.isBlank()) {
            throw new IllegalArgumentException("신청 ID와 회차 ID는 비어 있거나 공백일 수 없습니다");
        }
    }
}
