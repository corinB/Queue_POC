package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;

import java.util.Objects;

final class Hold {
    private final String holdId;
    private final HoldTarget target;

    Hold(String holdId, HoldTarget target) {
        Objects.requireNonNull(holdId, "선점 ID는 필수입니다");
        if (holdId.isBlank()) {
            throw new IllegalArgumentException("선점 ID는 비어 있거나 공백일 수 없습니다");
        }
        this.holdId = holdId;
        this.target = Objects.requireNonNull(target, "선점 대상은 필수입니다");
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
}
