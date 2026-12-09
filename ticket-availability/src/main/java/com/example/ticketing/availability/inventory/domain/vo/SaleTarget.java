package com.example.ticketing.availability.inventory.domain.vo;

import java.util.Objects;

public record SaleTarget(String holdId, String screeningId, String reservationId, TicketQuantity quantity) {
    public SaleTarget {
        requireId(holdId, "가예약 ID");
        requireId(screeningId, "회차 ID");
        requireId(reservationId, "예매 ID");
        Objects.requireNonNull(quantity, "판매 장수는 필수입니다");
        if (quantity.value() == 0) {
            throw new IllegalArgumentException("판매 장수는 1장 이상이어야 합니다");
        }
    }

    private static void requireId(String id, String name) {
        Objects.requireNonNull(id, name + "는 필수입니다");
        if (id.isBlank()) {
            throw new IllegalArgumentException(name + "는 비어 있거나 공백일 수 없습니다");
        }
    }
}
