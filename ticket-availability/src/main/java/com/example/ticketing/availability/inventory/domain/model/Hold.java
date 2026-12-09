package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;

import java.util.Objects;

public final class Hold {
    private final String holdId;
    private final HoldTarget target;
    private Status status = Status.HELD;

    Hold(String holdId, HoldTarget target) {
        this.holdId = requireHoldId(holdId);
        this.target = Objects.requireNonNull(target, "가예약 대상은 필수입니다");
    }

    public static Hold restore(String holdId, HoldTarget target, Status status) {
        Hold hold = new Hold(holdId, target);
        hold.status = Objects.requireNonNull(status, "가예약 상태는 필수입니다");
        return hold;
    }

    public String holdId() {
        return holdId;
    }

    public HoldTarget target() {
        return target;
    }

    public Status status() {
        return status;
    }

    public HoldTransitionResult protect() {
        if (status != Status.HELD) {
            return HoldTransitionResult.CONFLICT;
        }

        status = Status.PROTECTED;
        return HoldTransitionResult.PROTECTED;
    }

    public HoldTransitionResult unprotect() {
        if (status != Status.PROTECTED) {
            return HoldTransitionResult.CONFLICT;
        }

        status = Status.HELD;
        return HoldTransitionResult.HELD;
    }

    void markReleased() {
        status = Status.RELEASED;
    }

    void markConsumed() {
        status = Status.CONSUMED;
    }

    private static String requireHoldId(String holdId) {
        Objects.requireNonNull(holdId, "가예약 ID는 필수입니다");
        if (holdId.isBlank()) {
            throw new IllegalArgumentException("가예약 ID는 비어 있거나 공백일 수 없습니다");
        }
        return holdId;
    }

    public enum Status {
        HELD, PROTECTED, RELEASED, CONSUMED
    }
}
