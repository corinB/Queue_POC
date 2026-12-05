package com.example.ticketing.availability.inventory.domain.vo;

public record TicketQuantity(int value) {
    public static final TicketQuantity ZERO = new TicketQuantity(0);

    public TicketQuantity {
        if (value < 0) {
            throw new IllegalArgumentException("장수는 0장 이상이어야 합니다");
        }
    }
}
