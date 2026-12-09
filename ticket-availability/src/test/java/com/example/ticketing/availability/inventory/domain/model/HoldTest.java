package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("개별 가예약")
class HoldTest {
    @Test
    @DisplayName("개별 가예약의 보호와 미전송 확인은 거래 정보를 보존한다")
    void preservesTargetThroughProtection() {
        HoldTarget target = new HoldTarget("S-01", "B-01", 1, new TicketQuantity(3));
        Hold hold = new Hold("H-01", target);

        assertEquals(HoldTransitionResult.CONFLICT, hold.unprotect());
        assertEquals(HoldTransitionResult.PROTECTED, hold.protect());
        assertEquals(Hold.Status.PROTECTED, hold.status());
        assertEquals(HoldTransitionResult.CONFLICT, hold.protect());
        assertEquals(HoldTransitionResult.HELD, hold.unprotect());
        assertEquals(Hold.Status.HELD, hold.status());
        assertEquals("H-01", hold.holdId());
        assertEquals(target, hold.target());
    }
}
