package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("판매 대상")
class SaleTargetTest {
    private final TicketQuantity three = new TicketQuantity(3);

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    @DisplayName("비었거나 공백인 식별자를 거절한다")
    void rejectsBlankIds(String blank) {
        assertThrows(IllegalArgumentException.class, () -> new SaleTarget(blank, "S1", "R1", three));
        assertThrows(IllegalArgumentException.class, () -> new SaleTarget("H-01", blank, "R1", three));
        assertThrows(IllegalArgumentException.class, () -> new SaleTarget("H-01", "S1", blank, three));
    }

    @Test
    @DisplayName("거래 식별자와 장수가 모두 필요하다")
    void rejectsMissingValues() {
        assertThrows(NullPointerException.class, () -> new SaleTarget(null, "S1", "R1", three));
        assertThrows(NullPointerException.class, () -> new SaleTarget("H-01", null, "R1", three));
        assertThrows(NullPointerException.class, () -> new SaleTarget("H-01", "S1", null, three));
        assertThrows(NullPointerException.class, () -> new SaleTarget("H-01", "S1", "R1", null));
    }

    @Test
    @DisplayName("판매 대상은 1장 이상이어야 한다")
    void rejectsZeroQuantity() {
        assertThrows(IllegalArgumentException.class, () -> new SaleTarget("H-01", "S1", "R1", TicketQuantity.ZERO));
    }
}
