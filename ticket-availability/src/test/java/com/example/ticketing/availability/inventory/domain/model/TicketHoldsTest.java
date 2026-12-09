package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldBalance;
import com.example.ticketing.availability.inventory.domain.vo.HoldResult;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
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

@DisplayName("회차 가예약")
class TicketHoldsTest {
    private final TicketHolds holds = TicketHolds.open("S1", new TicketQuantity(10));

    @Nested
    @DisplayName("전량 가예약")
    class HoldAll {
        @ParameterizedTest
        @CsvSource({"3, 7", "10, 0"})
        @DisplayName("전량을 가예약하고 선택 버전과 대상 정보를 보존한다")
        void holdsAllTickets(int requested, int available) {
            HoldTarget target = target("S1", "R1", requested);

            HoldResult result = holds.holdAll("H-01", target);

            assertEquals(HoldResult.Status.HELD, result.status());
            assertEquals("H-01", result.hold().holdId());
            assertEquals(target, result.hold().target());
            assertEquals(Hold.Status.HELD, result.hold().status());
            assertBalance(available, requested);
        }

        @Test
        @DisplayName("11장을 요청하면 가용 10장을 보존한다")
        void preservesAvailabilityOnInsufficientStock() {
            HoldResult result = holds.holdAll("H-01", target("S1", "R1", 11));

            assertEquals(HoldResult.INSUFFICIENT, result);
            assertNull(result.hold());
            assertBalance(10, 0);
        }

        @Test
        @DisplayName("현재 가용 장수로 가예약 가능 여부를 판단한다")
        void holdCapacityDependsOnCurrentAvailability() {
            holds.holdAll("H-01", target("S1", "R1", 3));

            HoldResult result = holds.holdAll("H-02", target("S1", "R2", 2));

            assertEquals(HoldResult.Status.HELD, result.status());
            assertBalance(5, 5);
        }

        @Test
        @DisplayName("다른 회차의 요청을 거절한다")
        void rejectsAnotherScreening() {
            assertEquals(HoldResult.CONFLICT, holds.holdAll("H-01", target("S2", "R1", 3)));
            assertBalance(10, 0);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "  "})
        @DisplayName("비었거나 공백인 가예약 ID를 거절한다")
        void rejectsBlankId(String id) {
            assertThrows(IllegalArgumentException.class, () -> holds.holdAll(id, target("S1", "R1", 3)));
            assertBalance(10, 0);
        }

        @Test
        @DisplayName("가예약 필수값이 없으면 거절한다")
        void rejectsMissingInputs() {
            assertThrows(NullPointerException.class, () -> holds.holdAll(null, target("S1", "R1", 3)));
            assertThrows(NullPointerException.class, () -> holds.holdAll("H-01", null));
            assertBalance(10, 0);
        }
    }

    @Nested
    @DisplayName("해제와 결제 거절")
    class Release {
        @Test
        @DisplayName("가예약한 3장을 해제하고 종료된 가예약은 다시 해제하지 않는다")
        void releasesHeldTicketsOnce() {
            Hold hold = createHold();

            assertEquals(HoldTransitionResult.RELEASED, holds.release(hold));
            assertEquals(Hold.Status.RELEASED, hold.status());
            assertEquals(HoldTransitionResult.CONFLICT, holds.release(hold));
            assertEquals(HoldTransitionResult.CONFLICT, hold.protect());
            assertBalance(10, 0);
        }

        @Test
        @DisplayName("보호 중에는 일반 해제를 거절하고 미전송 확인 후에는 해제한다")
        void releasesAfterReturningFromProtection() {
            Hold hold = createHold();
            hold.protect();

            assertEquals(HoldTransitionResult.CONFLICT, holds.release(hold));
            assertEquals(Hold.Status.PROTECTED, hold.status());
            assertBalance(7, 3);

            assertEquals(HoldTransitionResult.HELD, hold.unprotect());
            assertEquals(HoldTransitionResult.RELEASED, holds.release(hold));
            assertBalance(10, 0);
        }

        @Test
        @DisplayName("결제 거절은 보호 중인 가예약을 해제한다")
        void releasesProtectedHoldOnPaymentRejection() {
            Hold hold = createHold();
            assertEquals(HoldTransitionResult.CONFLICT, holds.rejectPayment(hold));
            assertBalance(7, 3);
            hold.protect();

            assertEquals(HoldTransitionResult.RELEASED, holds.rejectPayment(hold));
            assertEquals(Hold.Status.RELEASED, hold.status());
            assertBalance(10, 0);
        }

        @Test
        @DisplayName("회차가 다르거나 충분한 가예약 장수가 없으면 대상과 잔량을 보존한다")
        void rejectsReleaseWithoutMatchingScreeningAndQuantity() {
            Hold otherScreening = TicketHolds.open("S2", new TicketQuantity(10))
                    .holdAll("H-01", target("S2", "R1", 3)).hold();
            Hold moreThanHeld = TicketHolds.open("S1", new TicketQuantity(10))
                    .holdAll("H-02", target("S1", "R1", 4)).hold();
            createHold();

            assertEquals(HoldTransitionResult.CONFLICT, holds.release(otherScreening));
            assertEquals(HoldTransitionResult.CONFLICT, holds.release(moreThanHeld));
            assertEquals(Hold.Status.HELD, otherScreening.status());
            assertEquals(Hold.Status.HELD, moreThanHeld.status());
            assertBalance(7, 3);
        }
    }

    @Nested
    @DisplayName("소진과 복구 반영")
    class ConsumeAndRestore {
        @Test
        @DisplayName("판매 확인으로 보호된 가예약을 소진하고 복구 확인 때 가용으로 돌린다")
        void consumesThenReflectsRestoration() {
            Hold hold = createHold();
            SaleTarget sale = sale("H-01", "S1", "R1", 3);
            assertEquals(HoldTransitionResult.CONFLICT, holds.consume(hold, sale));
            assertBalance(7, 3);
            hold.protect();

            assertEquals(HoldTransitionResult.CONSUMED, holds.consume(hold, sale));
            assertEquals(Hold.Status.CONSUMED, hold.status());
            assertEquals(HoldTransitionResult.CONFLICT, holds.consume(hold, sale));
            assertEquals(HoldTransitionResult.CONFLICT, holds.rejectPayment(hold));
            assertEquals(HoldTransitionResult.CONFLICT, hold.unprotect());
            assertBalance(7, 0);

            assertEquals(HoldTransitionResult.RESTORED, holds.reflectRestoration(sale));
            assertEquals(Hold.Status.CONSUMED, hold.status());
            assertBalance(10, 0);
        }

        @ParameterizedTest
        @CsvSource({"H-02, S1, R1, 3", "H-01, S2, R1, 3", "H-01, S1, R2, 3", "H-01, S1, R1, 2"})
        @DisplayName("판매 확인과 가예약의 거래 정보가 다르면 양쪽 상태를 보존한다")
        void rejectsMismatchedSale(String holdId, String screeningId, String reservationId, int quantity) {
            Hold hold = createHold();
            hold.protect();

            assertEquals(HoldTransitionResult.CONFLICT,
                    holds.consume(hold, sale(holdId, screeningId, reservationId, quantity)));
            assertEquals(Hold.Status.PROTECTED, hold.status());
            assertBalance(7, 3);
        }

        @Test
        @DisplayName("한 가예약을 결제 거절로 해제해도 다른 가예약을 판매 후 소진할 수 있다")
        void settlesTwoHoldsIndependently() {
            Hold rejected = createHold();
            Hold approved = holds.holdAll("H-02", target("S1", "R2", 2)).hold();
            rejected.protect();
            approved.protect();

            assertEquals(HoldTransitionResult.RELEASED, holds.rejectPayment(rejected));
            assertEquals(Hold.Status.PROTECTED, approved.status());
            assertBalance(8, 2);

            assertEquals(HoldTransitionResult.CONSUMED, holds.consume(approved, sale("H-02", "S1", "R2", 2)));
            assertEquals(Hold.Status.RELEASED, rejected.status());
            assertEquals(Hold.Status.CONSUMED, approved.status());
            assertBalance(8, 0);
        }

        @Test
        @DisplayName("다른 회차의 복구와 총량을 넘기는 복구를 거절한다")
        void rejectsInvalidRestoration() {
            Hold hold = createHold();
            hold.protect();
            holds.consume(hold, sale("H-01", "S1", "R1", 3));

            assertEquals(HoldTransitionResult.CONFLICT, holds.reflectRestoration(sale("H-01", "S2", "R1", 3)));
            assertEquals(HoldTransitionResult.CONFLICT, holds.reflectRestoration(sale("H-01", "S1", "R1", 4)));
            assertBalance(7, 0);
        }

        @Test
        @DisplayName("전이에 필요한 값이 없으면 거절한다")
        void rejectsMissingInputs() {
            Hold hold = createHold();
            hold.protect();

            assertThrows(NullPointerException.class, () -> holds.release(null));
            assertThrows(NullPointerException.class, () -> holds.rejectPayment(null));
            assertThrows(NullPointerException.class, () -> holds.consume(null, sale("H-01", "S1", "R1", 3)));
            assertThrows(NullPointerException.class, () -> holds.consume(hold, null));
            assertThrows(NullPointerException.class, () -> holds.reflectRestoration(null));
            assertEquals(Hold.Status.PROTECTED, hold.status());
            assertBalance(7, 3);
        }
    }

    @Test
    @DisplayName("회차와 총량이 유효해야 가예약을 개설할 수 있다")
    void validatesOpeningInputs() {
        TicketQuantity ten = new TicketQuantity(10);
        assertEquals("S1", holds.screeningId());
        assertThrows(NullPointerException.class, () -> TicketHolds.open(null, ten));
        assertThrows(NullPointerException.class, () -> TicketHolds.open("S1", null));
        assertThrows(IllegalArgumentException.class, () -> TicketHolds.open("", ten));
        assertThrows(IllegalArgumentException.class, () -> TicketHolds.open("  ", ten));
        assertThrows(IllegalArgumentException.class, () -> TicketHolds.open("S1", TicketQuantity.ZERO));
    }

    private Hold createHold() {
        return holds.holdAll("H-01", target("S1", "R1", 3)).hold();
    }

    private void assertBalance(int available, int held) {
        assertEquals(new HoldBalance(new TicketQuantity(10), new TicketQuantity(available), new TicketQuantity(held)),
                holds.balance());
    }

    private static HoldTarget target(String screeningId, String reservationId, int quantity) {
        return new HoldTarget(screeningId, reservationId, 1, new TicketQuantity(quantity));
    }

    private static SaleTarget sale(String holdId, String screeningId, String reservationId, int quantity) {
        return new SaleTarget(holdId, screeningId, reservationId, new TicketQuantity(quantity));
    }
}
