package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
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

@DisplayName("회차 판매 재고")
class TicketStockTest {
    private final TicketStock stock = TicketStock.open("S1", new TicketQuantity(10));
    private final SaleTarget original = sale("H-01", "S1", "R1", 3);

    @Nested
    @DisplayName("판매 확정")
    class ConfirmSale {
        @ParameterizedTest
        @ValueSource(ints = {3, 10})
        @DisplayName("가예약 원본과 승인 대상이 일치하면 요청 전량을 판매로 반영한다")
        void sellsAllApprovedTickets(int quantity) {
            assertSold(0);
            SaleTarget sameSale = sale("H-01", "S1", "R1", quantity);

            SaleResult result = stock.confirmSale(sameSale, sale("H-01", "S1", "R1", quantity));

            assertEquals(SaleResult.SOLD, result);
            assertSold(quantity);
        }

        @Test
        @DisplayName("3장 판매 후 8장 판매 요청을 거절한다")
        void rejectsSaleBeyondCapacity() {
            stock.confirmSale(original, original);
            SaleTarget second = sale("H-02", "S1", "R2", 8);

            assertEquals(SaleResult.INSUFFICIENT, stock.confirmSale(second, second));
            assertSold(3);
        }

        @ParameterizedTest
        @CsvSource({"H-02, S1, R1, 3", "H-01, S2, R1, 3", "H-01, S1, R2, 3", "H-01, S1, R1, 2"})
        @DisplayName("가예약과 승인 대상의 거래 정보가 다르면 판매를 반영하지 않는다")
        void rejectsMismatchedApproval(String holdId, String screeningId, String reservationId, int quantity) {
            SaleTarget different = sale(holdId, screeningId, reservationId, quantity);

            assertEquals(SaleResult.CONFLICT, stock.confirmSale(original, different));
            assertSold(0);
        }
    }

    @Nested
    @DisplayName("전량 복구")
    class RestoreSale {
        @Test
        @DisplayName("판매한 3장과 같은 취소 대상을 전량 복구한다")
        void restoresEntireSale() {
            stock.confirmSale(original, original);
            assertSold(3);

            assertEquals(SaleResult.RESTORED, stock.restoreSale(original, sale("H-01", "S1", "R1", 3)));
            assertSold(0);
        }

        @Test
        @DisplayName("판매량이 0장이면 일치하는 3장 취소 대상을 받아도 복구를 거절한다")
        void rejectsRestorationWithoutEnoughSoldTickets() {
            SaleTarget cancellation = sale("H-02", "S1", "R2", 3);

            assertEquals(SaleResult.INSUFFICIENT, stock.restoreSale(cancellation, cancellation));
            assertSold(0);
        }

        @ParameterizedTest
        @CsvSource({"H-02, S1, R1, 3", "H-01, S2, R1, 3", "H-01, S1, R2, 3", "H-01, S1, R1, 2"})
        @DisplayName("원판매와 취소 대상의 거래 정보가 다르면 판매량을 보존한다")
        void rejectsMismatchedCancellation(String holdId, String screeningId, String reservationId, int quantity) {
            stock.confirmSale(original, original);
            SaleTarget different = sale(holdId, screeningId, reservationId, quantity);

            assertEquals(SaleResult.CONFLICT, stock.restoreSale(original, different));
            assertSold(3);
        }
    }

    @Test
    @DisplayName("원본과 증거가 같은 거래여도 재고 회차가 다르면 거절한다")
    void rejectsAnotherScreeningEvenWithMatchingEvidence() {
        SaleTarget other = sale("H-01", "S2", "R1", 3);

        assertEquals(SaleResult.CONFLICT, stock.confirmSale(other, other));
        assertEquals(SaleResult.CONFLICT, stock.restoreSale(other, other));
        assertSold(0);
    }

    @Test
    @DisplayName("판매와 복구에 원거래와 처리 대상이 모두 필요하다")
    void rejectsMissingEvidence() {
        assertThrows(NullPointerException.class, () -> stock.confirmSale(null, original));
        assertThrows(NullPointerException.class, () -> stock.confirmSale(original, null));
        assertThrows(NullPointerException.class, () -> stock.restoreSale(null, original));
        assertThrows(NullPointerException.class, () -> stock.restoreSale(original, null));
        assertSold(0);
    }

    @Test
    @DisplayName("회차 ID와 양수인 총량이 있어야 재고를 개설한다")
    void validatesOpeningInputs() {
        TicketQuantity ten = new TicketQuantity(10);
        assertEquals("S1", stock.screeningId());
        assertThrows(NullPointerException.class, () -> TicketStock.open(null, ten));
        assertThrows(NullPointerException.class, () -> TicketStock.open("S1", null));
        assertThrows(IllegalArgumentException.class, () -> TicketStock.open("", ten));
        assertThrows(IllegalArgumentException.class, () -> TicketStock.open("  ", ten));
        assertThrows(IllegalArgumentException.class, () -> TicketStock.open("S1", TicketQuantity.ZERO));
    }

    private void assertSold(int sold) {
        assertEquals(new StockBalance(new TicketQuantity(10), new TicketQuantity(sold)), stock.balance());
    }

    private static SaleTarget sale(String holdId, String screeningId, String reservationId, int quantity) {
        return new SaleTarget(holdId, screeningId, reservationId, new TicketQuantity(quantity));
    }
}
