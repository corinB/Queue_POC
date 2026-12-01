package com.example.ticketing.availability.schedule.domain.model;

import java.time.Instant;
import java.util.stream.Stream;

import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningTimes;
import com.example.ticketing.availability.schedule.domain.vo.TotalAllocation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static com.example.ticketing.availability.schedule.domain.model.Screening.RegistrationMatch.CONFLICT;
import static com.example.ticketing.availability.schedule.domain.model.Screening.RegistrationMatch.SAME;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("상영 회차")
class ScreeningTest {
    private static final ScreeningId ID = new ScreeningId("screening-01");
    private static final Instant OPENS_AT = Instant.parse("2026-12-10T10:00:00Z");
    private static final Instant CLOSES_AT = Instant.parse("2026-12-11T09:00:00Z");
    private static final Instant STARTS_AT = Instant.parse("2026-12-11T10:00:00Z");
    private static final ScreeningTimes TIMES = new ScreeningTimes(OPENS_AT, CLOSES_AT, STARTS_AT);
    private static final TotalAllocation TOTAL_ALLOCATION = new TotalAllocation(100);
    private static final Instant REGISTERED_AT = Instant.parse("2026-12-09T00:00:00Z");

    @Nested
    @DisplayName("최초 등록")
    class Register {
        @Test
        @DisplayName("회차 ID와 세 시각, 최초 총량 100장, 등록 시점을 보존한다")
        void preservesFirstRegistration() {
            Screening screening = Screening.register(ID, TIMES, TOTAL_ALLOCATION, REGISTERED_AT);

            assertFirstRegistration(screening);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("missingInputs")
        @DisplayName("필수 값이 누락되면 등록을 거절한다")
        void rejectsMissingInput(String scenario, ScreeningId id, ScreeningTimes times,
                                 TotalAllocation allocation, Instant registeredAt) {
            assertThrows(NullPointerException.class, () -> Screening.register(id, times, allocation, registeredAt));
        }

        static Stream<Arguments> missingInputs() {
            return Stream.of(
                    Arguments.of("회차 ID 누락", null, TIMES, TOTAL_ALLOCATION, REGISTERED_AT),
                    Arguments.of("회차 시각 누락", ID, null, TOTAL_ALLOCATION, REGISTERED_AT),
                    Arguments.of("최초 총량 누락", ID, TIMES, null, REGISTERED_AT),
                    Arguments.of("등록 시점 누락", ID, TIMES, TOTAL_ALLOCATION, null)
            );
        }
    }

    @Nested
    @DisplayName("일정 재수신")
    class CheckRegistration {
        private final Screening screening = Screening.register(ID, TIMES, TOTAL_ALLOCATION, REGISTERED_AT);

        @Test
        @DisplayName("같은 값을 담은 새 입력을 반복 수신하면 매번 동일로 판정한다")
        void matchesRepeatedRegistrationsByValue() {
            ScreeningId receivedId = new ScreeningId("screening-01");
            ScreeningTimes receivedTimes = new ScreeningTimes(OPENS_AT, CLOSES_AT, STARTS_AT);
            TotalAllocation receivedAllocation = new TotalAllocation(100);

            assertEquals(SAME, screening.checkRegistration(receivedId, receivedTimes, receivedAllocation));
            assertEquals(SAME, screening.checkRegistration(receivedId, receivedTimes, receivedAllocation));
            assertFirstRegistration(screening);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("changedRegistrations")
        @DisplayName("세 시각이나 최초 총량 중 하나만 달라도 충돌로 판정하고 최초 등록을 보존한다")
        void detectsConflictAndPreservesFirstRegistration(String scenario, ScreeningTimes times,
                                                          TotalAllocation allocation) {
            assertEquals(CONFLICT, screening.checkRegistration(ID, times, allocation));

            assertEquals(SAME, screening.checkRegistration(ID, TIMES, TOTAL_ALLOCATION));
            assertFirstRegistration(screening);
        }

        static Stream<Arguments> changedRegistrations() {
            return Stream.of(
                    Arguments.of("최초 총량 100장에서 120장으로 변경", TIMES, new TotalAllocation(120)),
                    Arguments.of("오픈 변경",
                            new ScreeningTimes(OPENS_AT.plusSeconds(1), CLOSES_AT, STARTS_AT), TOTAL_ALLOCATION),
                    Arguments.of("마감 변경",
                            new ScreeningTimes(OPENS_AT, CLOSES_AT.plusSeconds(1), STARTS_AT), TOTAL_ALLOCATION),
                    Arguments.of("상영 시작 변경",
                            new ScreeningTimes(OPENS_AT, CLOSES_AT, STARTS_AT.plusSeconds(1)), TOTAL_ALLOCATION)
            );
        }

        @Test
        @DisplayName("다른 회차 ID는 비교를 거절한다")
        void rejectsDifferentScreeningId() {
            assertThrows(IllegalArgumentException.class, () -> screening.checkRegistration(
                    new ScreeningId("screening-02"), TIMES, TOTAL_ALLOCATION));
            assertFirstRegistration(screening);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("missingInputs")
        @DisplayName("필수 값이 누락되면 비교를 거절한다")
        void rejectsMissingInput(String scenario, ScreeningId id, ScreeningTimes times, TotalAllocation allocation) {
            assertThrows(NullPointerException.class, () -> screening.checkRegistration(id, times, allocation));
        }

        static Stream<Arguments> missingInputs() {
            return Stream.of(
                    Arguments.of("회차 ID 누락", null, TIMES, TOTAL_ALLOCATION),
                    Arguments.of("회차 시각 누락", ID, null, TOTAL_ALLOCATION),
                    Arguments.of("최초 총량 누락", ID, TIMES, null)
            );
        }
    }

    @Nested
    @DisplayName("접수 가능 시각")
    class AcceptsEntryAt {
        private final Screening screening = Screening.register(ID, TIMES, TOTAL_ALLOCATION, REGISTERED_AT);

        @ParameterizedTest(name = "{0}")
        @MethodSource("entryTimes")
        @DisplayName("오픈 정각부터 마감 직전까지만 접수 시각으로 인정한다")
        void checksEntryWindow(String scenario, Instant now, boolean expected) {
            assertEquals(expected, screening.acceptsEntryAt(now));
        }

        static Stream<Arguments> entryTimes() {
            return Stream.of(
                    Arguments.of("오픈 1나노초 전", OPENS_AT.minusNanos(1), false),
                    Arguments.of("오픈 정각", OPENS_AT, true),
                    Arguments.of("마감 1나노초 전", CLOSES_AT.minusNanos(1), true),
                    Arguments.of("마감 정각", CLOSES_AT, false),
                    Arguments.of("마감 1나노초 후", CLOSES_AT.plusNanos(1), false)
            );
        }

        @Test
        @DisplayName("현재 시각이 누락되면 판정을 거절한다")
        void rejectsMissingTime() {
            assertThrows(NullPointerException.class, () -> screening.acceptsEntryAt(null));
        }
    }

    private static void assertFirstRegistration(Screening screening) {
        assertAll(
                () -> assertEquals(ID, screening.id()),
                () -> assertEquals(TIMES, screening.times()),
                () -> assertEquals(TOTAL_ALLOCATION, screening.totalAllocation()),
                () -> assertEquals(REGISTERED_AT, screening.registeredAt())
        );
    }
}
