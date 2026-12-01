package com.example.ticketing.availability.schedule.domain.vo;

import java.time.Instant;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("회차 시각")
class ScreeningTimesTest {
    private static final Instant OPENS_AT = Instant.parse("2026-12-10T10:00:00Z");
    private static final Instant CLOSES_AT = Instant.parse("2026-12-11T09:00:00Z");
    private static final Instant STARTS_AT = Instant.parse("2026-12-11T10:00:00Z");

    @Test
    @DisplayName("오픈, 마감, 상영 시작 순서의 시각을 보존한다")
    void preservesOrderedTimes() {
        ScreeningTimes times = new ScreeningTimes(OPENS_AT, CLOSES_AT, STARTS_AT);

        assertEquals(OPENS_AT, times.opensAt());
        assertEquals(CLOSES_AT, times.closesAt());
        assertEquals(STARTS_AT, times.startsAt());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missingTimes")
    @DisplayName("필수 시각이 누락되면 거절한다")
    void rejectsMissingTime(String scenario, Instant opensAt, Instant closesAt, Instant startsAt) {
        assertThrows(NullPointerException.class, () -> new ScreeningTimes(opensAt, closesAt, startsAt));
    }

    static Stream<Arguments> missingTimes() {
        return Stream.of(
                Arguments.of("오픈 누락", null, CLOSES_AT, STARTS_AT),
                Arguments.of("마감 누락", OPENS_AT, null, STARTS_AT),
                Arguments.of("상영 시작 누락", OPENS_AT, CLOSES_AT, null)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("outOfOrderTimes")
    @DisplayName("인접한 시각이 같거나 역전되면 거절한다")
    void rejectsOutOfOrderTimes(String scenario, Instant opensAt, Instant closesAt, Instant startsAt) {
        assertThrows(IllegalArgumentException.class, () -> new ScreeningTimes(opensAt, closesAt, startsAt));
    }

    static Stream<Arguments> outOfOrderTimes() {
        return Stream.of(
                Arguments.of("오픈과 마감이 같음", CLOSES_AT, CLOSES_AT, STARTS_AT),
                Arguments.of("오픈이 마감보다 늦음", CLOSES_AT.plusNanos(1), CLOSES_AT, STARTS_AT),
                Arguments.of("마감과 상영 시작이 같음", OPENS_AT, STARTS_AT, STARTS_AT),
                Arguments.of("마감이 상영 시작보다 늦음", OPENS_AT, STARTS_AT.plusNanos(1), STARTS_AT)
        );
    }
}
