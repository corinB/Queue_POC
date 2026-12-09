package com.example.ticketing.availability.inventory.domain.vo;

import java.util.Objects;

public record HoldResult(Status status, String holdId, HoldTarget target) {
    public static final HoldResult INSUFFICIENT = new HoldResult(Status.INSUFFICIENT, null, null);
    public static final HoldResult CONFLICT = new HoldResult(Status.CONFLICT, null, null);

    public HoldResult {
        Objects.requireNonNull(status, "선점 결과 상태는 필수입니다");
        switch (status) {
            case HELD, ALREADY_HELD -> {
                Objects.requireNonNull(holdId, "성공한 선점에는 선점 ID가 필요합니다");
                Objects.requireNonNull(target, "성공한 선점에는 선점 대상이 필요합니다");
                if (holdId.isBlank()) {
                    throw new IllegalArgumentException("성공한 선점의 ID는 비어 있거나 공백일 수 없습니다");
                }
            }
            case INSUFFICIENT, CONFLICT -> {
                if (holdId != null || target != null) {
                    throw new IllegalArgumentException("실패한 선점에는 선점 ID와 대상을 담을 수 없습니다");
                }
            }
        }
    }

    public enum Status {
        HELD, ALREADY_HELD, INSUFFICIENT, CONFLICT
    }
}
