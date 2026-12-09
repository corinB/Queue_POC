package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("재고 구성")
class StockBalanceTest {
    @Nested
    @DisplayName("최초 재고 구성")
    class Initial {
        @Test
        @DisplayName("총량 100장을 모두 가용으로 두고 선점과 판매는 0장으로 시작한다")
        void startsWithAllTicketsAvailable() {
            StockBalance balance = StockBalance.initial(new TicketQuantity(100));

            assertEquals(100, balance.total().value());
            assertEquals(100, balance.available().value());
            assertEquals(0, balance.held().value());
            assertEquals(0, balance.sold().value());
        }

        @Test
        @DisplayName("총량이 0장이면 거절한다")
        void rejectsZeroTotal() {
            assertThrows(IllegalArgumentException.class, () -> StockBalance.initial(TicketQuantity.ZERO));
        }

        @Test
        @DisplayName("총량이 없으면 거절한다")
        void rejectsMissingTotal() {
            assertThrows(NullPointerException.class, () -> StockBalance.initial(null));
        }
    }

    @Nested
    @DisplayName("재고 수량 검증")
    class Validation {
        @ParameterizedTest
        @CsvSource({"100, 97, 3, 0", "100, 94, 3, 3", "100, 0, 0, 100"})
        @DisplayName("가용·선점·판매의 합이 총량과 같으면 각 장수를 보존한다")
        void preservesQuantities(int total, int available, int held, int sold) {
            StockBalance balance = new StockBalance(
                    new TicketQuantity(total),
                    new TicketQuantity(available),
                    new TicketQuantity(held),
                    new TicketQuantity(sold)
            );

            assertEquals(total, balance.total().value());
            assertEquals(available, balance.available().value());
            assertEquals(held, balance.held().value());
            assertEquals(sold, balance.sold().value());
        }

        @ParameterizedTest
        @CsvSource({
                "100, 96, 3, 0",
                "100, 98, 3, 0",
                "0, 0, 0, 0",
                "1, " + Integer.MAX_VALUE + ", " + Integer.MAX_VALUE + ", 3"
        })
        @DisplayName("총량이 0장이거나 가용·선점·판매의 합이 총량과 다르면 거절한다")
        void rejectsInvalidQuantities(int total, int available, int held, int sold) {
            TicketQuantity totalQuantity = new TicketQuantity(total);
            TicketQuantity availableQuantity = new TicketQuantity(available);
            TicketQuantity heldQuantity = new TicketQuantity(held);
            TicketQuantity soldQuantity = new TicketQuantity(sold);

            assertThrows(IllegalArgumentException.class,
                    () -> new StockBalance(totalQuantity, availableQuantity, heldQuantity, soldQuantity));
        }

        @ParameterizedTest(name = "{0} 누락")
        @MethodSource("missingQuantities")
        @DisplayName("총량·가용·선점·판매 중 하나라도 없으면 거절한다")
        void rejectsMissingQuantity(
                String missingQuantity, TicketQuantity total, TicketQuantity available, TicketQuantity held, TicketQuantity sold
        ) {
            assertThrows(NullPointerException.class, () -> new StockBalance(total, available, held, sold));
        }

        static Stream<Arguments> missingQuantities() {
            TicketQuantity hundred = new TicketQuantity(100);
            TicketQuantity zero = TicketQuantity.ZERO;

            return Stream.of(
                    Arguments.of("총량", null, hundred, zero, zero),
                    Arguments.of("가용", hundred, null, zero, zero),
                    Arguments.of("선점", hundred, hundred, null, zero),
                    Arguments.of("판매", hundred, hundred, zero, null)
            );
        }
    }
}
