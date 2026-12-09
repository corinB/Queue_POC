package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("판매 잔량")
class StockBalanceTest {
    @Nested
    @DisplayName("초기화와 수량 검증")
    class Validation {
        @Test
        @DisplayName("최초 판매량은 0장이다")
        void startsWithNoSales() {
            assertEquals(balance(10, 0), StockBalance.initial(new TicketQuantity(10)));
        }

        @ParameterizedTest
        @CsvSource({"0, 0", "10, 11"})
        @DisplayName("총량이 0장이거나 판매량이 총량을 넘으면 거절한다")
        void rejectsInvalidBalances(int total, int sold) {
            assertThrows(IllegalArgumentException.class, () -> balance(total, sold));
        }

        @Test
        @DisplayName("총량 또는 판매량이 없으면 거절한다")
        void rejectsMissingQuantities() {
            assertThrows(NullPointerException.class, () -> new StockBalance(null, TicketQuantity.ZERO));
            assertThrows(NullPointerException.class, () -> new StockBalance(new TicketQuantity(10), null));
        }
    }

    @Nested
    @DisplayName("판매량 반영")
    class ConfirmSale {
        @ParameterizedTest
        @CsvSource({"10, 0, 3, 3", "10, 3, 7, 10", "2147483647, 2147483646, 1, 2147483647"})
        @DisplayName("승인 장수만큼 판매량을 늘리고 원본을 보존한다")
        void increasesSoldCount(int total, int sold, int quantity, int expected) {
            StockBalance original = balance(total, sold);

            StockBalance result = original.confirmSale(new TicketQuantity(quantity));

            assertEquals(balance(total, expected), result);
            assertEquals(balance(total, sold), original);
        }

        @ParameterizedTest
        @CsvSource({"10, 3, 0", "10, 3, 8", "2147483647, 2147483647, 1"})
        @DisplayName("승인 장수가 0장이거나 총량을 넘게 되면 거절한다")
        void rejectsInvalidQuantity(int total, int sold, int requested) {
            StockBalance original = balance(total, sold);

            assertThrows(IllegalArgumentException.class, () -> original.confirmSale(new TicketQuantity(requested)));
            assertEquals(balance(total, sold), original);
        }

        @Test
        @DisplayName("승인 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 3).confirmSale(null));
        }
    }

    @Nested
    @DisplayName("판매량 복구")
    class RestoreSale {
        @Test
        @DisplayName("복구 장수만큼 판매량을 줄이고 원본을 보존한다")
        void reducesSoldCount() {
            StockBalance original = balance(10, 3);

            StockBalance result = original.restoreSale(new TicketQuantity(3));

            assertEquals(balance(10, 0), result);
            assertEquals(balance(10, 3), original);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 4})
        @DisplayName("복구 장수가 0장이거나 판매량을 넘으면 거절한다")
        void rejectsInvalidQuantity(int requested) {
            StockBalance original = balance(10, 3);

            assertThrows(IllegalArgumentException.class, () -> original.restoreSale(new TicketQuantity(requested)));
            assertEquals(balance(10, 3), original);
        }

        @Test
        @DisplayName("복구 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 3).restoreSale(null));
        }
    }

    private static StockBalance balance(int total, int sold) {
        return new StockBalance(new TicketQuantity(total), new TicketQuantity(sold));
    }
}
