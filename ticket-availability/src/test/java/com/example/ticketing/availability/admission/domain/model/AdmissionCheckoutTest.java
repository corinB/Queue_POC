package com.example.ticketing.availability.admission.domain.model;

import com.example.ticketing.availability.admission.domain.vo.ActiveEntryRef;
import com.example.ticketing.availability.admission.domain.vo.CheckoutCapacity;
import com.example.ticketing.availability.admission.domain.vo.WaitingLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdmissionCheckoutTest {
    private static final Instant ISSUED_AT = Instant.parse("2026-12-09T18:40:00Z");
    private static final Instant CHECKOUT_AT = Instant.parse("2026-12-09T18:40:29Z");
    private static final Instant EXPIRES_AT = Instant.parse("2026-12-09T18:40:30Z");
    private static final ActiveEntryRef A = new ActiveEntryRef("A", "S");
    private static final ActiveEntryRef B = new ActiveEntryRef("B", "S");

    @Test
    @DisplayName("정원이 한 명이면 선두가 먼저 입장하고 정원이 찬 동안 다음 선두는 대기한다")
    void admitsOnlyHeadWhileCapacityIsAvailable() {
        AdmissionQueue queue = new AdmissionQueue("S", new CheckoutCapacity(1));
        QueueEntry first = enqueue(queue, A, 0);
        QueueEntry second = enqueue(queue, B, 1);
        ActiveEntry firstBuyer = register("buyer-1", A);
        ActiveEntry secondBuyer = register("buyer-2", B);

        assertFalse(queue.admit(second, 1, true, secondBuyer.canEnterCheckout(B, CHECKOUT_AT)));
        assertEquals(0, queue.checkoutCount());
        assertTrue(queue.admit(first, 0, true, firstBuyer.canEnterCheckout(A, CHECKOUT_AT)));
        assertTrue(firstBuyer.enterCheckout(A, CHECKOUT_AT));
        assertTrue(secondBuyer.canEnterCheckout(B, CHECKOUT_AT));
        assertFalse(queue.admit(second, 0, true, true));

        assertEquals(1, queue.checkoutCount());
        assertTrue(first.isCheckingOut());
        assertTrue(firstBuyer.isCheckingOut());
        assertTrue(second.isWaiting());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "신청 만료 정각, true, 2026-12-09T18:40:30Z, false",
            "회차 접수 마감, false, 2026-12-09T18:40:29Z, true"
    })
    @DisplayName("정원에 여유가 있어도 회차 접수가 마감되거나 신청이 만료되면 선두 입장을 거절한다")
    void rejectsHeadWhenReceptionOrEntryIsClosed(
            String reason, boolean receptionOpen, Instant receivedAt, boolean expectedEntryValid) {
        AdmissionQueue queue = new AdmissionQueue("S", new CheckoutCapacity(1));
        QueueEntry first = enqueue(queue, A, 0);
        ActiveEntry buyer = register("buyer-1", A);

        boolean entryValid = buyer.canEnterCheckout(A, receivedAt);

        assertEquals(expectedEntryValid, entryValid);
        assertFalse(queue.admit(first, 0, receptionOpen, entryValid));
        if (!expectedEntryValid) {
            assertFalse(buyer.enterCheckout(A, receivedAt));
        }
        assertEquals(0, queue.checkoutCount());
        assertTrue(first.isWaiting());
        assertFalse(buyer.isCheckingOut());
    }

    @Test
    @DisplayName("결제 중에는 중복 입장과 예전 대기 요청을 무시하고 종료는 해당 신청만 제외한다")
    void preservesCurrentCheckoutWhenOldOperationsArrive() {
        AdmissionQueue queue = new AdmissionQueue("S", new CheckoutCapacity(2));
        QueueEntry first = enqueue(queue, A, 0);
        QueueEntry second = enqueue(queue, B, 1);
        ActiveEntry firstBuyer = register("buyer-1", A);
        ActiveEntry secondBuyer = new ActiveEntry("buyer-2");
        secondBuyer.register(B, Instant.parse("2026-12-09T18:40:01Z"));

        assertTrue(queue.admit(first, 0, true, firstBuyer.canEnterCheckout(A, CHECKOUT_AT)));
        assertTrue(firstBuyer.enterCheckout(A, CHECKOUT_AT));
        assertFalse(queue.admit(first, 0, true, true));
        assertFalse(firstBuyer.enterCheckout(A, CHECKOUT_AT));
        assertFalse(firstBuyer.refresh(A, true, CHECKOUT_AT, CHECKOUT_AT, Duration.ZERO));
        assertFalse(firstBuyer.expire(A, EXPIRES_AT));
        assertFalse(firstBuyer.cancel(A));
        queue.returnEntry(first);

        assertEquals(1, queue.checkoutCount());
        assertTrue(first.isCheckingOut());
        assertTrue(firstBuyer.isCheckingOut());
        assertEquals(Optional.of(A), firstBuyer.currentRef());
        assertTrue(firstBuyer.expiry().isEmpty());

        assertTrue(queue.finishCheckout(first));
        assertTrue(firstBuyer.finishCheckout(A));
        assertEquals(0, queue.checkoutCount());
        assertFalse(first.isWaiting());
        assertFalse(first.isCheckingOut());
        assertTrue(firstBuyer.currentRef().isEmpty());

        assertTrue(queue.admit(second, 0, true, secondBuyer.canEnterCheckout(B, EXPIRES_AT)));
        assertTrue(secondBuyer.enterCheckout(B, EXPIRES_AT));
        assertFalse(queue.finishCheckout(first));
        assertFalse(firstBuyer.finishCheckout(A));
        assertFalse(secondBuyer.finishCheckout(A));

        assertEquals(1, queue.checkoutCount());
        assertTrue(second.isCheckingOut());
        assertTrue(secondBuyer.isCheckingOut());
        assertEquals(Optional.of(B), secondBuyer.currentRef());
    }

    private static QueueEntry enqueue(AdmissionQueue queue, ActiveEntryRef entry, int waitingCount) {
        return queue.enqueue(entry.entryId(), true, true, waitingCount, new WaitingLimit(2)).orElseThrow();
    }

    private static ActiveEntry register(String buyerId, ActiveEntryRef entry) {
        ActiveEntry buyer = new ActiveEntry(buyerId);
        buyer.register(entry, ISSUED_AT);
        return buyer;
    }
}
