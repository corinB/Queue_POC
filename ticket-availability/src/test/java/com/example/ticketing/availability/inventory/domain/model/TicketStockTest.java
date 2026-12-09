package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("회차 재고")
class TicketStockTest {
    @Nested
    @DisplayName("개설")
    class Open {
        @ParameterizedTest
        @CsvSource({"screening-01, 100", "screening-02, 1"})
        @DisplayName("회차 ID를 보존하고 최초 총량 전체를 가용으로 둔다")
        void opensWithAllTicketsAvailable(String screeningId, int total) {
            TicketStock stock = TicketStock.open(screeningId, new TicketQuantity(total));

            assertEquals(screeningId, stock.screeningId());
            StockBalance balance = stock.balance();
            assertEquals(total, balance.total().value());
            assertEquals(total, balance.available().value());
            assertEquals(0, balance.held().value());
            assertEquals(0, balance.sold().value());
        }

        @Test
        @DisplayName("회차 ID가 없으면 거절한다")
        void rejectsMissingScreeningId() {
            TicketQuantity total = new TicketQuantity(100);

            assertThrows(NullPointerException.class, () -> TicketStock.open(null, total));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   "})
        @DisplayName("회차 ID가 비어 있거나 공백으로만 이루어지면 거절한다")
        void rejectsBlankScreeningId(String screeningId) {
            TicketQuantity total = new TicketQuantity(100);

            assertThrows(IllegalArgumentException.class, () -> TicketStock.open(screeningId, total));
        }

        @Test
        @DisplayName("최초 총량이 없으면 거절한다")
        void rejectsMissingTotal() {
            assertThrows(NullPointerException.class, () -> TicketStock.open("screening-01", null));
        }

        @Test
        @DisplayName("최초 총량이 0장이면 거절한다")
        void rejectsZeroTotal() {
            assertThrows(IllegalArgumentException.class, () -> TicketStock.open("screening-01", TicketQuantity.ZERO));
        }
    }
}
