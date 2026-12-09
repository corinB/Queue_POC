package com.example.ticketing.availability.admission.application;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AdmissionTimesTest {
    @Test
    @DisplayName("갱신 시각을 확인하고 회차 마감으로 구매 기한을 제한한다")
    void validatesTimeAndPreservesCloseLimit() {
        Instant now = Instant.parse("2026-12-09T09:59:00Z");
        assertFalse(AdmissionTimes.validRequestTime(now.minusSeconds(10), now, Duration.ofSeconds(5)));
        assertTrue(AdmissionTimes.validRequestTime(now.minusSeconds(5), now, Duration.ofSeconds(5)));
        assertEquals(now.plusSeconds(60), AdmissionTimes.purchaseDeadline(now, now.plusSeconds(60)));
    }
}
