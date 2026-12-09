package com.example.ticketing.availability.inventory.domain.vo;

import java.util.Objects;

public record HoldBalance(TicketQuantity total, TicketQuantity available, TicketQuantity held) {
    public HoldBalance {
        Objects.requireNonNull(total, "총량");
        Objects.requireNonNull(available, "가용 장수");
        Objects.requireNonNull(held, "가예약 장수");
        if (total.value() == 0 || (long) available.value() + held.value() > total.value()) {
            throw new IllegalArgumentException("총량은 1장 이상이며 가용과 가예약의 합 이상이어야 합니다");
        }
    }

    public static HoldBalance initial(TicketQuantity total) {
        return new HoldBalance(total, total, TicketQuantity.ZERO);
    }

    public HoldBalance holdAll(TicketQuantity quantity) {
        int requested = requireQuantityWithin(quantity, available.value());
        return new HoldBalance(total, new TicketQuantity(available.value() - requested),
                new TicketQuantity(held.value() + requested));
    }

    public HoldBalance release(TicketQuantity quantity) {
        int released = requireQuantityWithin(quantity, held.value());
        return new HoldBalance(total, new TicketQuantity(available.value() + released),
                new TicketQuantity(held.value() - released));
    }

    public HoldBalance consume(TicketQuantity quantity) {
        int consumed = requireQuantityWithin(quantity, held.value());
        return new HoldBalance(total, available, new TicketQuantity(held.value() - consumed));
    }

    public HoldBalance reflectRestoration(TicketQuantity quantity) {
        int restored = requireQuantityWithin(quantity, total.value() - available.value() - held.value());
        return new HoldBalance(total, new TicketQuantity(available.value() + restored), held);
    }

    private static int requireQuantityWithin(TicketQuantity quantity, int maximum) {
        int requested = Objects.requireNonNull(quantity, "요청 장수").value();
        if (requested == 0 || requested > maximum) {
            throw new IllegalArgumentException("요청 장수는 1장 이상이며 처리 가능한 장수 이하여야 합니다");
        }
        return requested;
    }
}
