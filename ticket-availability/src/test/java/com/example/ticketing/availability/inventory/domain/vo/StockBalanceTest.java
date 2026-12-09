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

    @Nested
    @DisplayName("전량 선점")
    class HoldAll {
        @ParameterizedTest
        @CsvSource({
                "10, 0, 0, 3, 7, 3",
                "6, 1, 3, 2, 4, 3",
                "3, 4, 3, 3, 0, 7"
        })
        @DisplayName("요청한 장수만 가용에서 선점으로 옮긴 새 구성을 반환한다")
        void movesRequestedTicketsToHeld(int available, int held, int sold, int requested,
                                       int remainingAvailable, int newHeld) {
            StockBalance original = balance(available, held, sold);

            StockBalance result = original.holdAll(new TicketQuantity(requested));

            assertEquals(balance(remainingAvailable, newHeld, sold), result);
            assertEquals(balance(available, held, sold), original);
        }

        @ParameterizedTest
        @CsvSource({"2, 5, 3, 3", "0, 0, 10, 1", "10, 0, 0, 0"})
        @DisplayName("요청 장수가 가용보다 많거나 0이면 재고 구성을 유지한다")
        void rejectsInvalidQuantity(int available, int held, int sold, int requested) {
            StockBalance original = balance(available, held, sold);

            assertThrows(IllegalArgumentException.class,
                    () -> original.holdAll(new TicketQuantity(requested)));

            assertEquals(balance(available, held, sold), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 재고 구성을 유지한다")
        void rejectsMissingQuantity() {
            StockBalance original = balance(10, 0, 0);

            assertThrows(NullPointerException.class, () -> original.holdAll(null));

            assertEquals(balance(10, 0, 0), original);
        }
    }

    @Nested
    @DisplayName("판매 확정")
    class ConfirmSale {
        @ParameterizedTest
        @CsvSource({
                "5, 5, 0, 3, 5, 2, 3",
                "7, 3, 0, 3, 7, 0, 3",
                "4, 3, 3, 2, 4, 1, 5"
        })
        @DisplayName("요청한 장수를 선점에서 판매로 옮긴 새 구성을 반환한다")
        void movesHeldTickets(int available, int held, int sold, int requested,
                              int newAvailable, int newHeld, int newSold) {
            StockBalance original = balance(available, held, sold);

            StockBalance result = original.confirmSale(new TicketQuantity(requested));

            assertEquals(balance(newAvailable, newHeld, newSold), result);
            assertEquals(balance(available, held, sold), original);
        }

        @ParameterizedTest
        @CsvSource({"0", "4"})
        @DisplayName("요청 장수가 0이거나 선점 장수를 넘으면 재고 구성을 유지한다")
        void rejectsInvalidQuantity(int requested) {
            StockBalance original = balance(7, 3, 0);

            assertThrows(IllegalArgumentException.class, () -> original.confirmSale(new TicketQuantity(requested)));

            assertEquals(balance(7, 3, 0), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 재고 구성을 유지한다")
        void rejectsMissingQuantity() {
            StockBalance original = balance(7, 3, 0);

            assertThrows(NullPointerException.class, () -> original.confirmSale(null));

            assertEquals(balance(7, 3, 0), original);
        }
    }


    @Nested
    @DisplayName("선점 해제")
    class Release {
        @ParameterizedTest
        @CsvSource({
                "5, 5, 0, 3, 8, 2, 0",
                "7, 3, 0, 3, 10, 0, 0",
                "4, 3, 3, 2, 6, 1, 3"
        })
        @DisplayName("요청한 장수를 선점에서 가용으로 옮긴 새 구성을 반환한다")
        void movesHeldTickets(int available, int held, int sold, int requested,
                              int newAvailable, int newHeld, int newSold) {
            StockBalance original = balance(available, held, sold);

            StockBalance result = original.release(new TicketQuantity(requested));

            assertEquals(balance(newAvailable, newHeld, newSold), result);
            assertEquals(balance(available, held, sold), original);
        }

        @ParameterizedTest
        @CsvSource({"0", "4"})
        @DisplayName("요청 장수가 0이거나 선점 장수를 넘으면 재고 구성을 유지한다")
        void rejectsInvalidQuantity(int requested) {
            StockBalance original = balance(7, 3, 0);

            assertThrows(IllegalArgumentException.class, () -> original.release(new TicketQuantity(requested)));

            assertEquals(balance(7, 3, 0), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 재고 구성을 유지한다")
        void rejectsMissingQuantity() {
            StockBalance original = balance(7, 3, 0);

            assertThrows(NullPointerException.class, () -> original.release(null));

            assertEquals(balance(7, 3, 0), original);
        }
    }

    @Nested
    @DisplayName("판매 재고 복구")
    class RestoreSale {
        @ParameterizedTest
        @CsvSource({
                "7, 0, 3, 10, 0",
                "5, 2, 3, 8, 0",
                "5, 0, 5, 8, 2"
        })
        @DisplayName("요청한 3장을 판매에서 가용으로 옮긴 새 구성을 반환한다")
        void restoresSoldTickets(int available, int held, int sold, int newAvailable, int newSold) {
            StockBalance original = balance(available, held, sold);

            StockBalance restored = original.restoreSale(new TicketQuantity(3));

            assertEquals(balance(newAvailable, held, newSold), restored);
            assertEquals(balance(available, held, sold), original);
        }

        @ParameterizedTest
        @CsvSource({"0", "4"})
        @DisplayName("요청 장수가 0이거나 판매 장수를 넘으면 재고 구성을 유지한다")
        void rejectsInvalidQuantity(int requested) {
            StockBalance original = balance(7, 0, 3);

            assertThrows(IllegalArgumentException.class, () -> original.restoreSale(new TicketQuantity(requested)));

            assertEquals(balance(7, 0, 3), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 재고 구성을 유지한다")
        void rejectsMissingQuantity() {
            StockBalance original = balance(7, 0, 3);

            assertThrows(NullPointerException.class, () -> original.restoreSale(null));

            assertEquals(balance(7, 0, 3), original);
        }
    }

    private static StockBalance balance(int available, int held, int sold) {
        return new StockBalance(new TicketQuantity(10), new TicketQuantity(available),
                new TicketQuantity(held), new TicketQuantity(sold));
    }
}
