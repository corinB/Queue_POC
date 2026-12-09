package com.example.ticketing.availability.reservation.domain.vo;

public record OrderTotal(int won) {
    private static final int UNIT_PRICE_WON = 10_000;

    public OrderTotal {
        if (won <= 0) {
            throw new IllegalArgumentException("결제 금액은 양수여야 합니다");
        }
    }

    public static OrderTotal forSelection(TicketSelection selection) {
        return new OrderTotal(selection.quantity() * UNIT_PRICE_WON);
    }
}
