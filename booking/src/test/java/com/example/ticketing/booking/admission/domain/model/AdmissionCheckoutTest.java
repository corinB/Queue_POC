package com.example.ticketing.booking.admission.domain.model;

import com.example.ticketing.booking.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.booking.admission.domain.vo.WaitingLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdmissionCheckoutTest {
    private static final Instant FIRST_CONFIRMATION = Instant.parse("2026-12-10T09:41:00Z");
    private static final Instant CLOSES_AT = Instant.parse("2026-12-10T10:00:00Z");

    @Test
    @DisplayName("마감 정각부터 새 확정을 차단하고 종료 근거에만 자리를 한 번 반환한다")
    void releasesOnlyAfterConfirmedClosure() {
        var queue = new AdmissionQueue("screening", new CheckoutCapacity(1));
        var entry = queue.enqueue("first", true, true, 0, new WaitingLimit(1)).orElseThrow();
        assertTrue(queue.beginPreparation(entry, 0, true, true));

        assertTrue(queue.authorizeConfirmation(entry, CLOSES_AT, CLOSES_AT).isEmpty());
        assertFalse(queue.recordClosed(entry));
        assertTrue(queue.beginClosing(entry));
        assertEquals(1, queue.checkoutCount());
        assertTrue(queue.authorizeConfirmation(entry, CLOSES_AT.minusMillis(1), CLOSES_AT).isEmpty());
        assertTrue(queue.recordClosed(entry));
        assertFalse(queue.recordClosed(entry));
        assertEquals(0, queue.checkoutCount());
    }

    @Test
    @DisplayName("확정이 먼저 성공했다면 종료 중에도 최초 입장 시각만 받아들이고 정원을 유지한다")
    void preservesFirstAuthorizationAcrossClosing() {
        var queue = new AdmissionQueue("screening", new CheckoutCapacity(1));
        var entry = queue.enqueue("first", true, true, 0, new WaitingLimit(1)).orElseThrow();
        assertTrue(queue.beginPreparation(entry, 0, true, true));

        assertEquals(Optional.of(FIRST_CONFIRMATION),
                queue.authorizeConfirmation(entry, FIRST_CONFIRMATION, CLOSES_AT));
        assertEquals(Optional.of(FIRST_CONFIRMATION),
                queue.authorizeConfirmation(entry, FIRST_CONFIRMATION.plusSeconds(60), CLOSES_AT));
        assertTrue(queue.beginClosing(entry));
        assertTrue(queue.authorizeConfirmation(entry, FIRST_CONFIRMATION.plusSeconds(120), CLOSES_AT).isEmpty());
        assertFalse(queue.recordConfirmed(entry, FIRST_CONFIRMATION.plusSeconds(120)));
        assertTrue(queue.recordConfirmed(entry, FIRST_CONFIRMATION));
        assertTrue(entry.isCheckingOut());
        assertFalse(queue.recordClosed(entry));
        assertEquals(1, queue.checkoutCount());
        assertTrue(queue.finishCheckout(entry));
        assertEquals(0, queue.checkoutCount());
    }
    @Test
    @DisplayName("준비가 끝나도 최초 입장 시각이 없으면 입장을 확정할 수 없다")
    void requiresAuthorizationBeforeRecordingAdmission() {
        var queue = new AdmissionQueue("screening", new CheckoutCapacity(1));
        var entry = queue.enqueue("first", true, true, 0, new WaitingLimit(1)).orElseThrow();
        assertTrue(queue.beginPreparation(entry, 0, true, true));

        assertFalse(queue.recordConfirmed(entry, Instant.parse("2026-12-10T09:41:00Z")));
        assertFalse(entry.isCheckingOut());
        assertEquals(1, queue.checkoutCount());
    }
    @Test
    @DisplayName("선두가 준비 중이면 자리를 점유하고 입장 확정 전까지 뒤 순번에 자리를 주지 않는다")
    void preparingKeepsTheLastSlot() {
        var queue = new AdmissionQueue("screening", new CheckoutCapacity(1));
        var first = queue.enqueue("first", true, true, 0, new WaitingLimit(2)).orElseThrow();
        var second = queue.enqueue("second", true, true, 1, new WaitingLimit(2)).orElseThrow();

        assertFalse(queue.beginPreparation(second, 1, true, true));
        assertTrue(queue.beginPreparation(first, 0, true, true));
        assertFalse(first.isCheckingOut());
        assertEquals(1, queue.checkoutCount());
        assertFalse(queue.beginPreparation(second, 0, true, true));
    }
}
