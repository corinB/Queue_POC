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

import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.ALREADY_RELEASED;
import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.ALREADY_SOLD;
import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.CONFLICT;
import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.NOT_FOUND;
import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.RELEASED;
import static com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult.SOLD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("회차 재고")
class TicketStockTest {
    private static final HoldTarget ORIGINAL = target("B-01", 3);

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

    @Nested
    @DisplayName("판매 확정")
    class ConfirmSale {
        private final TicketStock stock = stockWithHold();

        @Test
        @DisplayName("선점 3장 전량을 이동한다")
        void movesAllHeldTickets() {
            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));

            assertBalance(stock, 10, 7, 0, 3);
        }

        @Test
        @DisplayName("같은 처리를 반복해도 재고를 한 번만 변경한다")
        void replaysCompletedTransition() {
            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));

            assertEquals(ALREADY_SOLD, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 7, 0, 3);
        }

        @Test
        @DisplayName("반대 처리가 끝났으면 충돌하고 확정된 결과를 보존한다")
        void rejectsOppositeTerminalState() {
            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));

            assertEquals(CONFLICT, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 10, 0, 0);
            assertEquals(ALREADY_RELEASED, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 10, 0, 0);
        }

        @Test
        @DisplayName("등록되지 않은 선점 ID면 원래 선점을 보존한다")
        void rejectsUnknownHold() {
            assertEquals(NOT_FOUND, stock.confirmSale("H-404", ORIGINAL));

            assertHoldUnchanged();
        }

        @ParameterizedTest(name = "{0} 변경")
        @CsvSource({
                "회차, S-02, B-01, 1, 3",
                "예매, S-01, B-02, 1, 3",
                "선택 버전, S-01, B-01, 2, 3",
                "장수, S-01, B-01, 1, 2"
        })
        @DisplayName("선점 대상의 한 항목이라도 다르면 충돌한다")
        void rejectsDifferentTarget(String changedField, String screeningId, String bookingId,
                                    long selectionVersion, int quantity) {
            HoldTarget different = new HoldTarget(screeningId, bookingId, selectionVersion,
                    new TicketQuantity(quantity));

            assertEquals(CONFLICT, stock.confirmSale("H-01", different));
            assertHoldUnchanged();
        }

        @Test
        @DisplayName("선점 ID가 없으면 거절한다")
        void rejectsMissingHoldId() {
            assertThrows(NullPointerException.class, () -> stock.confirmSale(null, ORIGINAL));

            assertHoldUnchanged();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   "})
        @DisplayName("선점 ID가 비어 있거나 공백뿐이면 거절한다")
        void rejectsBlankHoldId(String holdId) {
            assertThrows(IllegalArgumentException.class, () -> stock.confirmSale(holdId, ORIGINAL));

            assertHoldUnchanged();
        }

        @Test
        @DisplayName("선점 대상이 없으면 거절한다")
        void rejectsMissingTarget() {
            assertThrows(NullPointerException.class, () -> stock.confirmSale("H-01", null));

            assertHoldUnchanged();
        }

        @Test
        @DisplayName("이미 처리했어도 다른 대상이면 중복 처리로 판정하지 않는다")
        void rejectsDifferentTargetAfterCompletion() {
            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));
            HoldTarget different = target("B-01", 2);

            assertEquals(CONFLICT, stock.confirmSale("H-01", different));
            assertBalance(stock, 10, 7, 0, 3);
            assertEquals(ALREADY_SOLD, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 7, 0, 3);
        }

        private void assertHoldUnchanged() {
            assertBalance(stock, 10, 7, 3);
            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 7, 0, 3);
        }
    }

    @Nested
    @DisplayName("선점 해제")
    class Release {
        private final TicketStock stock = stockWithHold();

        @Test
        @DisplayName("선점 3장 전량을 이동한다")
        void movesAllHeldTickets() {
            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));

            assertBalance(stock, 10, 10, 0, 0);
        }

        @Test
        @DisplayName("같은 처리를 반복해도 재고를 한 번만 변경한다")
        void replaysCompletedTransition() {
            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));

            assertEquals(ALREADY_RELEASED, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 10, 0, 0);
        }

        @Test
        @DisplayName("반대 처리가 끝났으면 충돌하고 확정된 결과를 보존한다")
        void rejectsOppositeTerminalState() {
            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));

            assertEquals(CONFLICT, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 7, 0, 3);
            assertEquals(ALREADY_SOLD, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 7, 0, 3);
        }

        @Test
        @DisplayName("등록되지 않은 선점 ID면 원래 선점을 보존한다")
        void rejectsUnknownHold() {
            assertEquals(NOT_FOUND, stock.release("H-404", ORIGINAL));

            assertHoldUnchanged();
        }

        @ParameterizedTest(name = "{0} 변경")
        @CsvSource({
                "회차, S-02, B-01, 1, 3",
                "예매, S-01, B-02, 1, 3",
                "선택 버전, S-01, B-01, 2, 3",
                "장수, S-01, B-01, 1, 2"
        })
        @DisplayName("선점 대상의 한 항목이라도 다르면 충돌한다")
        void rejectsDifferentTarget(String changedField, String screeningId, String bookingId,
                                    long selectionVersion, int quantity) {
            HoldTarget different = new HoldTarget(screeningId, bookingId, selectionVersion,
                    new TicketQuantity(quantity));

            assertEquals(CONFLICT, stock.release("H-01", different));
            assertHoldUnchanged();
        }

        @Test
        @DisplayName("선점 ID가 없으면 거절한다")
        void rejectsMissingHoldId() {
            assertThrows(NullPointerException.class, () -> stock.release(null, ORIGINAL));

            assertHoldUnchanged();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   "})
        @DisplayName("선점 ID가 비어 있거나 공백뿐이면 거절한다")
        void rejectsBlankHoldId(String holdId) {
            assertThrows(IllegalArgumentException.class, () -> stock.release(holdId, ORIGINAL));

            assertHoldUnchanged();
        }

        @Test
        @DisplayName("선점 대상이 없으면 거절한다")
        void rejectsMissingTarget() {
            assertThrows(NullPointerException.class, () -> stock.release("H-01", null));

            assertHoldUnchanged();
        }

        @Test
        @DisplayName("이미 처리했어도 다른 대상이면 중복 처리로 판정하지 않는다")
        void rejectsDifferentTargetAfterCompletion() {
            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));
            HoldTarget different = target("B-02", 3);

            assertEquals(CONFLICT, stock.release("H-01", different));
            assertBalance(stock, 10, 10, 0, 0);
            assertEquals(ALREADY_RELEASED, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 10, 0, 0);
        }

        private void assertHoldUnchanged() {
            assertBalance(stock, 10, 7, 3);
            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 10, 0, 0);
        }
    }


    @Nested
    @DisplayName("완료한 선점 이력")
    class HoldHistory {
        @ParameterizedTest(name = "{0} 후 재전송")
        @CsvSource({"SOLD, 7, 3, ALREADY_SOLD", "RELEASED, 10, 0, ALREADY_RELEASED"})
        @DisplayName("같은 선점 요청에는 최초 ID와 대상을 반환하고 완료 상태를 유지한다")
        void replaysOriginalHold(HoldTransitionResult completed, int available, int sold,
                                 HoldTransitionResult expectedReplay) {
            TicketStock stock = stockWithHold();
            assertEquals(completed, completeHold(stock, completed));

            HoldResult replay = stock.holdAll("H-01", target("B-01", 3));

            assertHold(replay, Status.ALREADY_HELD, "H-01", ORIGINAL);
            assertBalance(stock, 10, available, 0, sold);
            assertEquals(expectedReplay, completeHold(stock, completed));
            assertBalance(stock, 10, available, 0, sold);
        }

        @ParameterizedTest(name = "{0} 후 새 ID")
        @CsvSource({"SOLD, 7, 3, ALREADY_SOLD", "RELEASED, 10, 0, ALREADY_RELEASED"})
        @DisplayName("같은 선택에 다른 선점 ID를 등록하면 충돌한다")
        void rejectsNewHoldIdForSameSelection(HoldTransitionResult completed, int available, int sold,
                                             HoldTransitionResult expectedReplay) {
            TicketStock stock = stockWithHold();
            assertEquals(completed, completeHold(stock, completed));

            HoldResult conflict = stock.holdAll("H-03", ORIGINAL);

            assertFailure(conflict, Status.CONFLICT);
            assertBalance(stock, 10, available, 0, sold);
            assertEquals(expectedReplay, completeHold(stock, completed));
            assertBalance(stock, 10, available, 0, sold);
        }

        @Test
        @DisplayName("첫 선점을 판매하고 둘째 선점을 해제하면 각 선점의 장수만 옮긴다")
        void sellsFirstAndReleasesSecond() {
            TicketStock stock = stockWithHold();
            HoldTarget second = target("B-02", 2);
            assertHold(stock.holdAll("H-02", second), Status.HELD, "H-02", second);

            assertEquals(SOLD, stock.confirmSale("H-01", ORIGINAL));
            assertBalance(stock, 10, 5, 2, 3);
            assertEquals(RELEASED, stock.release("H-02", second));
            assertBalance(stock, 10, 7, 0, 3);
        }

        @Test
        @DisplayName("첫 선점을 해제하고 둘째 선점을 판매하면 각 선점의 장수만 옮긴다")
        void releasesFirstAndSellsSecond() {
            TicketStock stock = stockWithHold();
            HoldTarget second = target("B-02", 2);
            assertHold(stock.holdAll("H-02", second), Status.HELD, "H-02", second);

            assertEquals(RELEASED, stock.release("H-01", ORIGINAL));
            assertBalance(stock, 10, 8, 2, 0);
            assertEquals(SOLD, stock.confirmSale("H-02", second));
            assertBalance(stock, 10, 8, 0, 2);
        }

        private HoldTransitionResult completeHold(TicketStock stock, HoldTransitionResult completed) {
            return switch (completed) {
                case SOLD -> stock.confirmSale("H-01", ORIGINAL);
                case RELEASED -> stock.release("H-01", ORIGINAL);
                default -> throw new IllegalArgumentException();
            };
        }
    }

    private static TicketStock stockWithHold() {
        TicketStock stock = openStock(10);
        assertHold(stock.holdAll("H-01", ORIGINAL), Status.HELD, "H-01", ORIGINAL);
        return stock;
    }

    private static void assertBalance(TicketStock stock, int total, int available, int held, int sold) {
        StockBalance expected = new StockBalance(new TicketQuantity(total), new TicketQuantity(available),
                new TicketQuantity(held), new TicketQuantity(sold));
        assertEquals(expected, stock.balance());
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
