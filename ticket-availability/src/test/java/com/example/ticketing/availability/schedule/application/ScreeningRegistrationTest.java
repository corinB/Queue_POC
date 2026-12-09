package com.example.ticketing.availability.schedule.application;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScreeningRegistrationTest {
    @Test
    @DisplayName("같은 회차 재수신은 최초 등록값으로 대조한다")
    void comparesRepeatedRegistration() {
        Instant opens = Instant.parse("2026-12-09T09:00:00Z");
        ScreeningRegistration initial = new ScreeningRegistration("event-1", "screening-1", opens,
                opens.plusSeconds(600), opens.plusSeconds(1200), 100, opens.minusSeconds(600));
        ScreeningRegistration repeat = new ScreeningRegistration("event-2", "screening-1", opens,
                opens.plusSeconds(600), opens.plusSeconds(1200), 100, opens.minusSeconds(300));
        ScreeningRegistration conflict = new ScreeningRegistration("event-3", "screening-1", opens,
                opens.plusSeconds(600), opens.plusSeconds(1200), 101, opens.minusSeconds(300));

        assertTrue(repeat.matches(initial.toScreening()));
        assertFalse(conflict.matches(initial.toScreening()));
        assertEquals(opens.minusSeconds(600), initial.toScreening().registeredAt());
    }
}
