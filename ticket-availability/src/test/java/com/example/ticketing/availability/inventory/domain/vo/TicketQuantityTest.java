package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("장수")
class TicketQuantityTest {
    @Test
    @DisplayName("0장은 ZERO와 같은 값이다")
    void acceptsZero() {
        TicketQuantity quantity = new TicketQuantity(0);

        assertEquals(0, quantity.value());
        assertEquals(TicketQuantity.ZERO, quantity);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20, Integer.MAX_VALUE})
    @DisplayName("개인 구매 한도인 19장을 넘어도 재고 장수를 그대로 보존한다")
    void acceptsPositiveQuantity(int value) {
        assertEquals(value, new TicketQuantity(value).value());
    }

    @Test
    @DisplayName("장수가 음수이면 거절한다")
    void rejectsNegativeQuantity() {
        assertThrows(IllegalArgumentException.class, () -> new TicketQuantity(-1));
    }
}
