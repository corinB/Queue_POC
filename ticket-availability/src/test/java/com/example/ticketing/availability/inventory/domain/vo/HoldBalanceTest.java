package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("가예약 잔량")
class HoldBalanceTest {
    @Nested
    @DisplayName("초기화와 수량 검증")
    class Validation {
        @Test
        @DisplayName("초기에 총량을 모두 가용으로 둔다")
        void startsWithAllTicketsAvailable() {
            assertEquals(balance(10, 10, 0), HoldBalance.initial(new TicketQuantity(10)));
        }

        @Test
        @DisplayName("3장 소진 후 가용 7장과 가예약 0장을 허용한다")
        void acceptsBalanceAfterConsumption() {
            HoldBalance result = balance(10, 7, 0);

            assertEquals(new TicketQuantity(10), result.total());
            assertEquals(new TicketQuantity(7), result.available());
            assertEquals(TicketQuantity.ZERO, result.held());
        }

        @ParameterizedTest
        @CsvSource({"0, 0, 0", "10, 8, 3", "2147483647, 2147483647, 1"})
        @DisplayName("총량이 0장이거나 가용과 가예약의 합이 총량을 넘으면 거절한다")
        void rejectsInvalidBalances(int total, int available, int held) {
            assertThrows(IllegalArgumentException.class, () -> balance(total, available, held));
        }

        @Test
        @DisplayName("초기화에 총량 0장 또는 누락을 허용하지 않는다")
        void rejectsInvalidInitialTotal() {
            assertThrows(IllegalArgumentException.class, () -> HoldBalance.initial(TicketQuantity.ZERO));
            assertThrows(NullPointerException.class, () -> HoldBalance.initial(null));
        }

        @Test
        @DisplayName("총량·가용·가예약 중 하나라도 없으면 거절한다")
        void rejectsMissingQuantities() {
            TicketQuantity ten = new TicketQuantity(10);
            TicketQuantity zero = TicketQuantity.ZERO;

            assertThrows(NullPointerException.class, () -> new HoldBalance(null, ten, zero));
            assertThrows(NullPointerException.class, () -> new HoldBalance(ten, null, zero));
            assertThrows(NullPointerException.class, () -> new HoldBalance(ten, ten, null));
        }
    }

    @Nested
    @DisplayName("전량 가예약")
    class HoldAll {
        @ParameterizedTest
        @CsvSource({"10, 3, 7", "10, 10, 0", "2147483647, 2147483647, 0"})
        @DisplayName("요청 장수만큼 가용에서 가예약으로 옮기고 원본을 보존한다")
        void movesAvailableToHeld(int total, int requested, int remainingAvailable) {
            HoldBalance original = HoldBalance.initial(new TicketQuantity(total));

            HoldBalance result = original.holdAll(new TicketQuantity(requested));

            assertEquals(balance(total, remainingAvailable, requested), result);
            assertEquals(balance(total, total, 0), original);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 8})
        @DisplayName("요청이 0장이거나 가용 장수를 넘으면 거절한다")
        void rejectsInvalidQuantity(int requested) {
            HoldBalance original = balance(10, 7, 3);

            assertThrows(IllegalArgumentException.class, () -> original.holdAll(new TicketQuantity(requested)));
            assertEquals(balance(10, 7, 3), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 10, 0).holdAll(null));
        }
    }

    @Nested
    @DisplayName("가예약 해제")
    class Release {
        @Test
        @DisplayName("가예약 3장을 가용으로 옮기고 원본을 보존한다")
        void returnsHeldTicketsToAvailable() {
            HoldBalance original = balance(10, 7, 3);

            HoldBalance result = original.release(new TicketQuantity(3));

            assertEquals(balance(10, 10, 0), result);
            assertEquals(balance(10, 7, 3), original);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 4})
        @DisplayName("요청이 0장이거나 가예약 장수를 넘으면 거절한다")
        void rejectsInvalidQuantity(int requested) {
            HoldBalance original = balance(10, 7, 3);

            assertThrows(IllegalArgumentException.class, () -> original.release(new TicketQuantity(requested)));
            assertEquals(balance(10, 7, 3), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 7, 3).release(null));
        }
    }

    @Nested
    @DisplayName("가예약 소진")
    class Consume {
        @Test
        @DisplayName("가예약 3장을 소진하고 가용 장수와 원본을 보존한다")
        void consumesHeldTickets() {
            HoldBalance original = balance(10, 7, 3);

            HoldBalance result = original.consume(new TicketQuantity(3));

            assertEquals(balance(10, 7, 0), result);
            assertEquals(balance(10, 7, 3), original);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 4})
        @DisplayName("요청이 0장이거나 가예약 장수를 넘으면 거절한다")
        void rejectsInvalidQuantity(int requested) {
            HoldBalance original = balance(10, 7, 3);

            assertThrows(IllegalArgumentException.class, () -> original.consume(new TicketQuantity(requested)));
            assertEquals(balance(10, 7, 3), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 7, 3).consume(null));
        }
    }

    @Nested
    @DisplayName("재고 복구 반영")
    class ReflectRestoration {
        @ParameterizedTest
        @CsvSource({"10, 7, 0, 3, 10", "10, 5, 2, 3, 8", "2147483647, 2147483646, 0, 1, 2147483647"})
        @DisplayName("복구 장수를 가용에 더하고 가예약과 원본을 보존한다")
        void makesRestoredTicketsAvailable(int total, int available, int held, int restored, int newAvailable) {
            HoldBalance original = balance(total, available, held);

            HoldBalance result = original.reflectRestoration(new TicketQuantity(restored));

            assertEquals(balance(total, newAvailable, held), result);
            assertEquals(balance(total, available, held), original);
        }

        @ParameterizedTest
        @CsvSource({"10, 7, 0, 0", "10, 6, 1, 4", "2147483647, 2147483647, 0, 1"})
        @DisplayName("요청이 0장이거나 복구 가능한 장수를 넘으면 거절한다")
        void rejectsInvalidQuantity(int total, int available, int held, int requested) {
            HoldBalance original = balance(total, available, held);

            assertThrows(IllegalArgumentException.class,
                    () -> original.reflectRestoration(new TicketQuantity(requested)));
            assertEquals(balance(total, available, held), original);
        }

        @Test
        @DisplayName("요청 장수가 없으면 거절한다")
        void rejectsMissingQuantity() {
            assertThrows(NullPointerException.class, () -> balance(10, 7, 0).reflectRestoration(null));
        }
    }

    private static HoldBalance balance(int total, int available, int held) {
        return new HoldBalance(new TicketQuantity(total), new TicketQuantity(available), new TicketQuantity(held));
    }
}
