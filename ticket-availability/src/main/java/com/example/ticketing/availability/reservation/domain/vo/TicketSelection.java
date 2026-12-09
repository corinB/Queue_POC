package com.example.ticketing.availability.reservation.domain.vo;

public record TicketSelection(long version, int quantity) {
    private static final int MIN_QUANTITY = 1;
    private static final int MAX_QUANTITY = 19;

    public TicketSelection {
        if (version < 1) {
            throw new IllegalArgumentException("수량 선택 번호는 1 이상이어야 합니다");
        }
        if (!allowsQuantity(quantity)) {
            throw new IllegalArgumentException("선택 수량은 1장 이상 19장 이하여야 합니다");
        }
    }

    public static boolean allowsQuantity(int quantity) {
        return quantity >= MIN_QUANTITY && quantity <= MAX_QUANTITY;
    }
}
