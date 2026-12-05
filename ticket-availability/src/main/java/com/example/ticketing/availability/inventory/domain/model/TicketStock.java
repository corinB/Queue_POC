package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;

import java.util.Objects;

public final class TicketStock {
    private final String screeningId;
    private final StockBalance balance;

    private TicketStock(String screeningId, StockBalance balance) {
        this.screeningId = screeningId;
        this.balance = balance;
    }

    public static TicketStock open(String screeningId, TicketQuantity total) {
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (screeningId.isBlank()) {
            throw new IllegalArgumentException("회차 ID는 비어 있거나 공백일 수 없습니다");
        }

        return new TicketStock(screeningId, StockBalance.initial(total));
    }

    public String screeningId() {
        return screeningId;
    }

    public StockBalance balance() {
        return balance;
    }
}
