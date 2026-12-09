package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldResult;
import com.example.ticketing.availability.inventory.domain.vo.HoldResult.Status;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Nested
    @DisplayName("전량 선점")
    class HoldAll {
        @ParameterizedTest
        @CsvSource({"3, 7", "10, 0"})
        @DisplayName("가용으로 충당할 수 있는 요청을 전량 선점한다")
        void holdsAllRequestedTickets(int requested, int remaining) {
            TicketStock stock = openStock(10);
            HoldTarget target = target("B-01", requested);

            HoldResult result = stock.holdAll("H-01", target);

            assertHold(result, Status.HELD, "H-01", target);
            assertBalance(stock, 10, remaining, requested);
        }

        @Test
        @DisplayName("재고가 부족하면 일부를 차감하거나 선택을 점유하지 않는다")
        void leavesStockAndSelectionAvailableWhenInsufficient() {
            TicketStock stock = openStock(3);
            stock.holdAll("H-02", target("B-02", 1));
            HoldTarget target = target("B-01", 3);

            HoldResult insufficient = stock.holdAll("H-01", target);
            HoldResult newAttempt = stock.holdAll("H-03", target);

            assertFailure(insufficient, Status.INSUFFICIENT);
            assertFailure(newAttempt, Status.INSUFFICIENT);
            assertBalance(stock, 3, 2, 1);
        }

        @Test
        @DisplayName("가용이 충분하면 서로 다른 예매의 요청을 각각 선점한다")
        void holdsTicketsForTwoBookings() {
            TicketStock stock = openStock(10);
            HoldTarget first = target("B-01", 3);
            HoldTarget second = target("B-02", 2);

            HoldResult firstResult = stock.holdAll("H-01", first);
            HoldResult secondResult = stock.holdAll("H-02", second);

            assertHold(firstResult, Status.HELD, "H-01", first);
            assertHold(secondResult, Status.HELD, "H-02", second);
            assertBalance(stock, 10, 5, 5);
        }

        @Test
        @DisplayName("두 요청을 모두 충당할 수 없으면 먼저 선점한 예매만 수량을 확보한다")
        void holdsOnlyFirstRequestWhenStockCannotCoverBoth() {
            TicketStock stock = openStock(3);
            HoldTarget first = target("B-01", 2);

            HoldResult firstResult = stock.holdAll("H-01", first);
            HoldResult secondResult = stock.holdAll("H-02", target("B-02", 2));

            assertHold(firstResult, Status.HELD, "H-01", first);
            assertFailure(secondResult, Status.INSUFFICIENT);
            assertBalance(stock, 3, 1, 2);
        }
    }

    @Nested
    @DisplayName("선점 재요청")
    class Replay {
        @ParameterizedTest
        @CsvSource({"3, 7", "10, 0"})
        @DisplayName("장수와 가용 재고에 관계없이 같은 요청에는 최초 선점을 반환한다")
        void replaysEquivalentRequestWithoutDeduction(int requested, int remaining) {
            TicketStock stock = openStock(10);
            HoldTarget original = target("B-01", requested);
            stock.holdAll("H-01", original);

            HoldResult result = stock.holdAll("H-01", target("B-01", requested));

            assertHold(result, Status.ALREADY_HELD, "H-01", original);
            assertBalance(stock, 10, remaining, requested);
        }
    }

    @Nested
    @DisplayName("선점 충돌")
    class Conflict {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "같은 ID의 다른 장수, H-01, S-01, B-01, 1, 2",
                "같은 ID의 다른 예매, H-01, S-01, B-02, 1, 3",
                "같은 ID의 다른 선택 버전, H-01, S-01, B-01, 2, 3",
                "같은 ID의 다른 회차, H-01, S-02, B-01, 1, 3",
                "같은 선택의 다른 선점 ID, H-02, S-01, B-01, 1, 3",
                "새 ID의 다른 회차, H-02, S-02, B-02, 1, 3"
        })
        @DisplayName("선점 ID나 선택이 충돌하거나 회차가 다르면 최초 선점을 유지한다")
        void preservesOriginalHoldOnConflict(String scenario, String holdId, String screeningId,
                                            String bookingId, long selectionVersion, int requested) {
            TicketStock stock = openStock(10);
            HoldTarget original = target("B-01", 3);
            stock.holdAll("H-01", original);
            HoldTarget conflicting = new HoldTarget(screeningId, bookingId, selectionVersion,
                    new TicketQuantity(requested));

            HoldResult result = stock.holdAll(holdId, conflicting);

            assertFailure(result, Status.CONFLICT);
            assertBalance(stock, 10, 7, 3);
            assertHold(stock.holdAll("H-01", original), Status.ALREADY_HELD, "H-01", original);
            assertBalance(stock, 10, 7, 3);
        }
    }

    @Nested
    @DisplayName("선점 입력 검증")
    class Validation {
        @Test
        @DisplayName("선점 ID가 없으면 거절하고 재고를 유지한다")
        void rejectsMissingHoldId() {
            TicketStock stock = openStock(10);

            assertThrows(NullPointerException.class, () -> stock.holdAll(null, target("B-01", 3)));

            assertBalance(stock, 10, 10, 0);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   "})
        @DisplayName("선점 ID가 비어 있거나 공백으로만 이루어지면 거절하고 재고를 유지한다")
        void rejectsBlankHoldId(String holdId) {
            TicketStock stock = openStock(10);

            assertThrows(IllegalArgumentException.class, () -> stock.holdAll(holdId, target("B-01", 3)));

            assertBalance(stock, 10, 10, 0);
        }

        @Test
        @DisplayName("선점 대상이 없으면 거절하고 재고를 유지한다")
        void rejectsMissingTarget() {
            TicketStock stock = openStock(10);

            assertThrows(NullPointerException.class, () -> stock.holdAll("H-01", null));

            assertBalance(stock, 10, 10, 0);
        }
    }

    private static TicketStock openStock(int total) {
        return TicketStock.open("S-01", new TicketQuantity(total));
    }

    private static HoldTarget target(String bookingId, int quantity) {
        return new HoldTarget("S-01", bookingId, 1, new TicketQuantity(quantity));
    }

    private static void assertHold(HoldResult result, Status status, String holdId, HoldTarget target) {
        assertEquals(status, result.status());
        assertEquals(holdId, result.holdId());
        assertEquals(target, result.target());
    }

    private static void assertFailure(HoldResult result, Status status) {
        assertEquals(status, result.status());
        assertNull(result.holdId());
        assertNull(result.target());
    }

    private static void assertBalance(TicketStock stock, int total, int available, int held) {
        StockBalance expected = new StockBalance(new TicketQuantity(total), new TicketQuantity(available),
                new TicketQuantity(held), TicketQuantity.ZERO);
        assertEquals(expected, stock.balance());
    }
}
