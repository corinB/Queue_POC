package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;

import java.util.Objects;

final class Hold {
    private final String holdId;
    private final HoldTarget target;
    private Status status = Status.HELD;

    Hold(String holdId, HoldTarget target) {
        this.holdId = requireHoldId(holdId);
        this.target = Objects.requireNonNull(target, "선점 대상은 필수입니다");
    }

    static String requireHoldId(String holdId) {
        Objects.requireNonNull(holdId, "선점 ID는 필수입니다");
        if (holdId.isBlank()) {
            throw new IllegalArgumentException("선점 ID는 비어 있거나 공백일 수 없습니다");
        }
        return holdId;
    }

    String holdId() {
        return holdId;
    }

    HoldTarget target() {
        return target;
    }

    boolean matches(HoldTarget target) {
        return this.target.equals(target);
    }

    enum Status {
        HELD, SOLD, RELEASED
    }

    Status status() {
        return status;
    }

    HoldTransitionResult confirmSale() {
        return switch (status) {
            case HELD -> {
                status = Status.SOLD;
                yield HoldTransitionResult.SOLD;
            }
            case SOLD -> HoldTransitionResult.ALREADY_SOLD;
            case RELEASED -> HoldTransitionResult.CONFLICT;
        };
    }

    HoldTransitionResult release() {
        return switch (status) {
            case HELD -> {
                status = Status.RELEASED;
                yield HoldTransitionResult.RELEASED;
            }
            case SOLD -> HoldTransitionResult.CONFLICT;
            case RELEASED -> HoldTransitionResult.ALREADY_RELEASED;
        };
    }
}
