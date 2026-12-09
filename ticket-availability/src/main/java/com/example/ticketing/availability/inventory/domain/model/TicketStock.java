package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;

import java.util.Objects;

public final class TicketStock {
    private final String screeningId;
    private StockBalance balance;

    private TicketStock(String screeningId, StockBalance balance) {
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (screeningId.isBlank()) {
            throw new IllegalArgumentException("회차 ID는 비어 있거나 공백일 수 없습니다");
        }
        this.screeningId = screeningId;
        this.balance = Objects.requireNonNull(balance, "판매 재고는 필수입니다");
    }

    public static TicketStock open(String screeningId, TicketQuantity total) {
        return new TicketStock(screeningId, StockBalance.initial(total));
    }

    public static TicketStock restore(String screeningId, StockBalance balance) {
        return new TicketStock(screeningId, balance);
    }

    public String screeningId() {
        return screeningId;
    }

    public StockBalance balance() {
        return balance;
    }

    public SaleResult confirmSale(SaleTarget originalHold, SaleTarget approval) {
        if (!matchesOriginal(originalHold, approval)) {
            return SaleResult.CONFLICT;
        }

        TicketQuantity quantity = originalHold.quantity();
        if (quantity.value() > balance.total().value() - balance.sold().value()) {
            return SaleResult.INSUFFICIENT;
        }

        balance = balance.confirmSale(quantity);
        return SaleResult.SOLD;
    }

    public SaleResult restoreSale(SaleTarget originalSale, SaleTarget cancellation) {
        if (!matchesOriginal(originalSale, cancellation)) {
            return SaleResult.CONFLICT;
        }

        TicketQuantity quantity = originalSale.quantity();
        if (quantity.value() > balance.sold().value()) {
            return SaleResult.INSUFFICIENT;
        }

        balance = balance.restoreSale(quantity);
        return SaleResult.RESTORED;
    }

    private boolean matchesOriginal(SaleTarget original, SaleTarget request) {
        Objects.requireNonNull(original, "원거래는 필수입니다");
        Objects.requireNonNull(request, "처리 대상은 필수입니다");
        return screeningId.equals(original.screeningId()) && original.equals(request);
    }
}
