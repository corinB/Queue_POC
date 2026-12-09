package com.example.ticketing.availability.inventory.domain.vo;

import java.util.Objects;

public record StockBalance(TicketQuantity total, TicketQuantity sold) {
    public StockBalance {
        Objects.requireNonNull(total, "총량은 필수입니다");
        Objects.requireNonNull(sold, "판매 장수는 필수입니다");
        if (total.value() == 0 || sold.value() > total.value()) {
            throw new IllegalArgumentException("총량은 1장 이상이며 판매 장수 이상이어야 합니다");
        }
    }

    public static StockBalance initial(TicketQuantity total) {
        return new StockBalance(total, TicketQuantity.ZERO);
    }

    public StockBalance confirmSale(TicketQuantity quantity) {
        int confirmed = Objects.requireNonNull(quantity, "승인 장수는 필수입니다").value();
        if (confirmed == 0 || confirmed > total.value() - sold.value()) {
            throw new IllegalArgumentException("승인 장수는 1장 이상이며 남은 판매 가능 장수 이하여야 합니다");
        }
        return new StockBalance(total, new TicketQuantity(sold.value() + confirmed));
    }

    public StockBalance restoreSale(TicketQuantity quantity) {
        int restored = Objects.requireNonNull(quantity, "복구 장수는 필수입니다").value();
        if (restored == 0 || restored > sold.value()) {
            throw new IllegalArgumentException("복구 장수는 1장 이상이며 판매 장수 이하여야 합니다");
        }
        return new StockBalance(total, new TicketQuantity(sold.value() - restored));
    }
}
