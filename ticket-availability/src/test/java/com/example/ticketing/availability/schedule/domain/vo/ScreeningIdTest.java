package com.example.ticketing.availability.schedule.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("회차 ID")
class ScreeningIdTest {
    @Test
    @DisplayName("발행된 ID의 값을 보존한다")
    void preservesIssuedValue() {
        assertEquals("screening-01", new ScreeningId("screening-01").value());
    }

    @Test
    @DisplayName("ID가 누락되면 거절한다")
    void rejectsMissingId() {
        assertThrows(NullPointerException.class, () -> new ScreeningId(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\n", "\u3000"})
    @DisplayName("빈 값과 공백으로만 이루어진 ID를 거절한다")
    void rejectsBlankId(String value) {
        assertThrows(IllegalArgumentException.class, () -> new ScreeningId(value));
    }
}
