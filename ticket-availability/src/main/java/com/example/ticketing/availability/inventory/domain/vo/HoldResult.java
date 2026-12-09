package com.example.ticketing.availability.inventory.domain.vo;

import com.example.ticketing.availability.inventory.domain.model.Hold;

import java.util.Objects;

public record HoldResult(Status status, Hold hold) {
    public static final HoldResult INSUFFICIENT = new HoldResult(Status.INSUFFICIENT, null);
    public static final HoldResult CONFLICT = new HoldResult(Status.CONFLICT, null);

    public HoldResult {
        Objects.requireNonNull(status, "가예약 결과 상태는 필수입니다");
        if (status == Status.HELD) {
            Objects.requireNonNull(hold, "가예약 성공에는 가예약 건이 필요합니다");
        } else if (hold != null) {
            throw new IllegalArgumentException("가예약 실패에는 가예약 건을 담을 수 없습니다");
        }
    }

    public enum Status {
        HELD, INSUFFICIENT, CONFLICT
    }
}
