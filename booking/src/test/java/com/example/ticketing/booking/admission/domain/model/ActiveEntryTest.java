package com.example.ticketing.booking.admission.domain.model;

import com.example.ticketing.booking.admission.domain.vo.ActiveEntryRef;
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

class ActiveEntryTest {
    @Test
    @DisplayName("준비가 시작되면 기존 활성 신청을 유지하며 구매 입장은 기다린다")
    void preparingRetainsBuyerWithoutCheckout() {
        var now = Instant.parse("2026-12-10T09:40:00Z");
        var entry = new ActiveEntry("buyer");
        var first = new ActiveEntryRef("first", "screening");
        entry.register(first, now);

        assertTrue(entry.beginPreparation(first, now));
        assertFalse(entry.isCheckingOut());
        assertFalse(entry.expire(first, now.plusSeconds(900)));
        assertFalse(entry.cancel(first));
        assertEquals(ActiveEntry.Registration.REJECTED,
                entry.register(new ActiveEntryRef("second", "other"), now.plusSeconds(900)));
    }
    @Test
    @DisplayName("종료 진행 중에는 기존 신청이 점유를 유지하고 종료 확인 뒤 새 회차에 신청할 수 있다")
    void retainsBuyerUntilConfirmedClosure() {
        var active = new ActiveEntry("buyer");
        active.register(X, ISSUED_AT);
        assertTrue(active.beginPreparation(X, ISSUED_AT));
        assertFalse(active.recordClosed(X));
        assertTrue(active.beginClosing(X));
        assertFalse(active.recordClosed(Y));
        assertEquals(ActiveEntry.Registration.REJECTED, active.register(Y, ISSUED_AT));
        assertTrue(active.recordClosed(X));
        assertEquals(ActiveEntry.Registration.ACCEPTED, active.register(Y, ISSUED_AT));
    }

    @Test
    @DisplayName("종료 전에 확정된 같은 신청은 구매 종료까지 활성 상태다")
    void confirmedCheckoutWinsOverClosing() {
        var active = new ActiveEntry("buyer");
        active.register(X, ISSUED_AT);
        assertTrue(active.beginPreparation(X, ISSUED_AT));
        assertTrue(active.beginClosing(X));
        assertFalse(active.recordConfirmed(Y));
        assertTrue(active.recordConfirmed(X));
        assertFalse(active.recordClosed(X));
        assertEquals(ActiveEntry.Registration.REJECTED, active.register(Y, ISSUED_AT));
        assertTrue(active.finishCheckout(X));
        assertEquals(ActiveEntry.Registration.ACCEPTED, active.register(Y, ISSUED_AT));
    }

    private static final Instant ISSUED_AT = Instant.parse("2026-12-09T18:40:00Z");
    private static final Duration ALLOWED_SKEW = Duration.ofSeconds(2);
    private static final ActiveEntryRef X = new ActiveEntryRef("X", "S");
    private static final ActiveEntryRef Y = new ActiveEntryRef("Y", "T");

    @Test
    @DisplayName("같은 회차 재신청은 기존 신청과 기한을 유지하고 다른 회차 신청은 거절한다")
    void reusesCurrentEntryForSameScreening() {
        ActiveEntry activeEntry = new ActiveEntry("buyer-1");

        assertEquals(ActiveEntry.Registration.ACCEPTED, activeEntry.register(X, ISSUED_AT));
        assertEquals(Optional.of(X), activeEntry.currentRef());
        assertExpiry(activeEntry, "2026-12-09T18:40:30Z");

        Instant retryAt = Instant.parse("2026-12-09T18:40:10Z");
        assertEquals(ActiveEntry.Registration.REUSED, activeEntry.register(new ActiveEntryRef("X-new", "S"), retryAt));
        assertEquals(Optional.of(X), activeEntry.currentRef());
        assertExpiry(activeEntry, "2026-12-09T18:40:30Z");

        assertEquals(ActiveEntry.Registration.REJECTED, activeEntry.register(Y, retryAt));
        assertEquals(Optional.of(X), activeEntry.currentRef());
        assertExpiry(activeEntry, "2026-12-09T18:40:30Z");
    }

    @Test
    @DisplayName("유효한 갱신 뒤 만료 작업은 최신 기한 정각부터 신청을 끝낸다")
    void rechecksLatestExpiryAfterRefresh() {
        ActiveEntry activeEntry = new ActiveEntry("buyer-1");
        activeEntry.register(X, ISSUED_AT);
        Instant requestedAt = Instant.parse("2026-12-09T18:40:27Z");
        Instant receivedAt = Instant.parse("2026-12-09T18:40:29Z");

        assertTrue(activeEntry.refresh(X, true, requestedAt, receivedAt, ALLOWED_SKEW));
        assertExpiry(activeEntry, "2026-12-09T18:40:59Z");
        assertFalse(activeEntry.expire(X, Instant.parse("2026-12-09T18:40:30Z")));
        assertEquals(Optional.of(X), activeEntry.currentRef());

        Instant deadline = Instant.parse("2026-12-09T18:40:59Z");
        assertFalse(activeEntry.refresh(X, true, deadline, deadline, ALLOWED_SKEW));
        assertExpiry(activeEntry, "2026-12-09T18:40:59Z");
        assertTrue(activeEntry.expire(X, deadline));
        assertTrue(activeEntry.currentRef().isEmpty());
        assertTrue(activeEntry.expiry().isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "허용 오차 2초에 시간차 3초, true, 2026-12-09T18:40:13Z",
            "회차 접수 마감, false, 2026-12-09T18:40:10Z"
    })
    @DisplayName("시간차가 허용 오차를 넘거나 회차 접수가 마감되면 갱신을 거절한다")
    void rejectsRefreshWithoutChangingExpiry(String reason, boolean receptionOpen, Instant requestedAt) {
        ActiveEntry activeEntry = new ActiveEntry("buyer-1");
        activeEntry.register(X, ISSUED_AT);
        Instant receivedAt = Instant.parse("2026-12-09T18:40:10Z");

        assertFalse(activeEntry.refresh(X, receptionOpen, requestedAt, receivedAt, ALLOWED_SKEW));

        assertEquals(Optional.of(X), activeEntry.currentRef());
        assertExpiry(activeEntry, "2026-12-09T18:40:30Z");
    }

    @Test
    @DisplayName("취소한 신청의 지연 갱신·취소·만료는 새 신청에 영향을 주지 않는다")
    void ignoresDelayedOperationsForReplacedEntry() {
        ActiveEntry activeEntry = new ActiveEntry("buyer-1");
        activeEntry.register(X, ISSUED_AT);
        assertTrue(activeEntry.cancel(X));
        assertTrue(activeEntry.currentRef().isEmpty());
        assertTrue(activeEntry.expiry().isEmpty());

        Instant nextIssuedAt = Instant.parse("2026-12-09T18:40:15Z");
        assertEquals(ActiveEntry.Registration.ACCEPTED, activeEntry.register(Y, nextIssuedAt));
        Instant lateRefreshAt = Instant.parse("2026-12-09T18:40:20Z");

        assertFalse(activeEntry.refresh(X, true, lateRefreshAt, lateRefreshAt, ALLOWED_SKEW));
        assertFalse(activeEntry.cancel(X));
        assertFalse(activeEntry.expire(X, Instant.parse("2026-12-09T18:40:45Z")));

        assertEquals(Optional.of(Y), activeEntry.currentRef());
        assertExpiry(activeEntry, "2026-12-09T18:40:45Z");
    }

    private static void assertExpiry(ActiveEntry activeEntry, String expected) {
        assertEquals(Instant.parse(expected), activeEntry.expiry().orElseThrow().value());
    }
}
