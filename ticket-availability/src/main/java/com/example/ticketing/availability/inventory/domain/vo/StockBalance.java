package com.example.ticketing.availability.inventory.domain.vo;

import java.util.Objects;

public record StockBalance(TicketQuantity total, TicketQuantity available, TicketQuantity held, TicketQuantity sold) {
    public StockBalance {
        Objects.requireNonNull(total, "총량은 필수입니다");
        Objects.requireNonNull(available, "가용 장수는 필수입니다");
        Objects.requireNonNull(held, "선점 장수는 필수입니다");
        Objects.requireNonNull(sold, "판매 장수는 필수입니다");

        if (total.value() < 1) {
            throw new IllegalArgumentException("재고 총량은 1장 이상이어야 합니다");
        }

        long accountedTickets = (long) available.value() + held.value() + sold.value();
        if (accountedTickets != total.value()) {
            throw new IllegalArgumentException("가용·선점·판매 장수의 합은 총량과 같아야 합니다");
        }
    }

    public static StockBalance initial(TicketQuantity total) {
        return new StockBalance(total, total, TicketQuantity.ZERO, TicketQuantity.ZERO);
    }

    public StockBalance holdAll(TicketQuantity quantity) {
        int requested = Objects.requireNonNull(quantity, "선점 장수는 필수입니다").value();
        if (requested == 0 || requested > available.value()) {
            throw new IllegalArgumentException("선점 장수는 1장 이상이고 가용 장수 이하여야 합니다");
        }

        return new StockBalance(total, new TicketQuantity(available.value() - requested),
                new TicketQuantity(held.value() + requested), sold);
    }

    public StockBalance confirmSale(TicketQuantity quantity) {
        int requested = requireHeldQuantity(quantity);
        return new StockBalance(total, available, new TicketQuantity(held.value() - requested),
                new TicketQuantity(sold.value() + requested));
    }

    public StockBalance release(TicketQuantity quantity) {
        int requested = requireHeldQuantity(quantity);
        return new StockBalance(total, new TicketQuantity(available.value() + requested),
                new TicketQuantity(held.value() - requested), sold);
    }

    public StockBalance restoreSale(TicketQuantity quantity) {
        int requested = Objects.requireNonNull(quantity, "복구 장수는 필수입니다").value();
        if (requested == 0 || requested > sold.value()) {
            throw new IllegalArgumentException("복구 장수는 1장 이상이고 판매 장수 이하여야 합니다");
        }

        return new StockBalance(total, new TicketQuantity(available.value() + requested), held,
                new TicketQuantity(sold.value() - requested));
    }

    private int requireHeldQuantity(TicketQuantity quantity) {
        int requested = Objects.requireNonNull(quantity, "처리할 장수는 필수입니다").value();
        if (requested == 0 || requested > held.value()) {
            throw new IllegalArgumentException("처리할 장수는 1장 이상이고 선점 장수 이하여야 합니다");
        }
        return requested;
    }
}
