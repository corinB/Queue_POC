package com.example.ticketing.availability.reservation.application;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckoutReleaseRegistrationNotificationTest {
    private static final Instant NOW = Instant.parse("2026-12-10T10:02:03Z");
    private static final CheckoutReleaseWork WORK = new CheckoutReleaseWork("entry", "screening", "buyer", "reservation",
            "order", CheckoutReleaseWork.Outcome.SOLD, NOW, "event");
    private final List<String> calls = new ArrayList<>();
    private final List<CheckoutReleaseWork> notified = new ArrayList<>();
    private final Store store = new Store();

    @Test
    @DisplayName("Redis 등록과 DB 확인 뒤 같은 이벤트로 알림을 보낸다")
    void notifiesAfterRegistrationAndConfirmation() {
        var registration = registration(true, Optional.of(work -> {
            calls.add("notify");
            notified.add(work);
        }));
        registration.register(WORK);
        registration.register(WORK);

        assertEquals(List.of("redis", "database", "notify", "redis", "database", "notify"), calls);
        assertEquals(List.of(WORK, WORK), notified);
    }

    @Test
    @DisplayName("Redis 또는 DB 확인 실패 뒤에는 알림을 보내지 않는다")
    void skipsNotificationWithoutBothConfirmations() {
        Optional<CheckoutReleaseNotifier> notifier = Optional.of(notified::add);
        assertThrows(IllegalStateException.class, () -> registration(false, notifier).register(WORK));
        assertEquals(List.of("redis"), calls);
        assertEquals(List.of(), notified);

        store.failConfirmation = true;
        assertThrows(IllegalStateException.class, () -> registration(true, notifier).register(WORK));
        assertEquals(List.of("redis", "redis", "database"), calls);
        assertEquals(List.of(), notified);
    }

    @Test
    @DisplayName("알림 실패 또는 비활성화에도 Redis와 DB 등록은 한 번 진행한다")
    void optionalFailureDoesNotRepeatRegistration() {
        assertDoesNotThrow(() -> registration(true, Optional.of(work -> {
            calls.add("notify");
            throw new IllegalStateException("broker unavailable");
        })).register(WORK));
        assertEquals(List.of("redis", "database", "notify"), calls);

        calls.clear();
        registration(true, Optional.empty()).register(WORK);
        assertEquals(List.of("redis", "database"), calls);
    }

    private CheckoutReleaseRegistration registration(boolean accepted, Optional<CheckoutReleaseNotifier> notifier) {
        return new CheckoutReleaseRegistration(store, work -> {
            calls.add("redis");
            return accepted;
        }, Clock.fixed(NOW, ZoneOffset.UTC), notifier);
    }

    private class Store implements CheckoutReleaseWorkStore {
        private boolean failConfirmation;

        @Override
        public void record(CheckoutReleaseWork work) {
            throw new AssertionError("registration must not create work");
        }

        @Override
        public List<CheckoutReleaseWork> pending(CheckoutReleaseWork after, int limit) {
            return List.of();
        }

        @Override
        public void markRegistered(CheckoutReleaseWork work, Instant registeredAt) {
            calls.add("database");
            assertEquals(WORK, work);
            assertEquals(NOW, registeredAt);
            if (failConfirmation) {
                throw new IllegalStateException("database unavailable");
            }
        }
    }
}
