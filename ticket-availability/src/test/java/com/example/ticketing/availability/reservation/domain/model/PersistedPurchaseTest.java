package com.example.ticketing.availability.reservation.domain.model;

import com.example.ticketing.availability.inventory.domain.model.Hold;
import com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult;
import com.example.ticketing.availability.inventory.domain.model.TicketHolds;
import com.example.ticketing.availability.inventory.domain.model.TicketStock;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistedPurchaseTest {
    @Test
    @DisplayName("저장한 선점 예매를 복원해도 선택 버전과 최초 기한을 유지한다")
    void restoresReservationWithItsOriginalSelectionAndDeadline() {
        Instant admittedAt = Instant.parse("2026-12-09T09:00:00Z");
        Reservation reservation = Reservation.create("reservation-1", "entry-1", "screen-1", "order-1",
                admittedAt, admittedAt.plusSeconds(600));
        assertTrue(reservation.selectTickets(0, 2, 10, admittedAt));
        var evidence = new Reservation.HoldEvidence("hold-1", "screen-1", "reservation-1", 1, 2);
        assertTrue(reservation.confirmHold(evidence, admittedAt.plusSeconds(1)));

        Reservation restored = Reservation.restore(reservation.snapshot());

        assertEquals(Reservation.Status.FULLY_HELD, restored.status());
        assertEquals(reservation.selection(), restored.selection());
        assertEquals(reservation.purchaseDeadline(), restored.purchaseDeadline());
        assertEquals(evidence, restored.hold().orElseThrow());
        assertFalse(restored.selectTickets(1, 1, 10, admittedAt.plusSeconds(2)));
    }

    @Test
    @DisplayName("저장한 재고와 가예약을 복원해도 보호 상태와 판매 잔량을 보존한다")
    void restoresProtectedHoldAndStockBalance() {
        var quantity = new TicketQuantity(2);
        var target = new HoldTarget("screen-1", "reservation-1", 1, quantity);
        TicketHolds holds = TicketHolds.open("screen-1", new TicketQuantity(10));
        Hold hold = holds.holdAll("hold-1", target).hold();
        hold.protect();
        TicketStock stock = TicketStock.open("screen-1", new TicketQuantity(10));
        var sale = new SaleTarget("hold-1", "screen-1", "reservation-1", quantity);
        stock.confirmSale(sale, sale);

        Hold restoredHold = Hold.restore(hold.holdId(), hold.target(), hold.status());
        TicketHolds restoredHolds = TicketHolds.restore(holds.screeningId(), holds.balance());
        TicketStock restoredStock = TicketStock.restore(stock.screeningId(), stock.balance());

        assertEquals(HoldTransitionResult.CONFLICT, restoredHolds.release(restoredHold));
        assertEquals(new TicketQuantity(8), restoredHolds.balance().available());
        assertEquals(quantity, restoredStock.balance().sold());
    }
}
