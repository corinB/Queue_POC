package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("선점")
class HoldTest {
    private final HoldTarget target = new HoldTarget("S-01", "B-01", 1, new TicketQuantity(3));

    @Nested
    @DisplayName("생성")
    class Creation {
        @Test
        @DisplayName("선점 ID와 대상을 보존한다")
        void preservesHoldIdAndTarget() {
            Hold hold = new Hold("H-01", target);

            assertEquals("H-01", hold.holdId());
            assertEquals(target, hold.target());
        }

        @Test
        @DisplayName("선점 ID가 없으면 거절한다")
        void rejectsMissingHoldId() {
            assertThrows(NullPointerException.class, () -> new Hold(null, target));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   "})
        @DisplayName("선점 ID가 비어 있거나 공백으로만 이루어지면 거절한다")
        void rejectsBlankHoldId(String holdId) {
            assertThrows(IllegalArgumentException.class, () -> new Hold(holdId, target));
        }

        @Test
        @DisplayName("선점 대상이 없으면 거절한다")
        void rejectsMissingTarget() {
            assertThrows(NullPointerException.class, () -> new Hold("H-01", null));
        }
    }

    @Nested
    @DisplayName("대상 일치")
    class Matches {
        @Test
        @DisplayName("별도로 만든 대상의 모든 값이 같으면 일치한다")
        void matchesEquivalentTarget() {
            Hold hold = new Hold("H-01", target);
            HoldTarget equivalentTarget = new HoldTarget("S-01", "B-01", 1, new TicketQuantity(3));

            assertTrue(hold.matches(equivalentTarget));
        }

        @ParameterizedTest(name = "{0} 변경")
        @CsvSource({
                "회차, S-02, B-01, 1, 3",
                "예매, S-01, B-02, 1, 3",
                "선택 버전, S-01, B-01, 2, 3",
                "장수, S-01, B-01, 1, 2"
        })
        @DisplayName("회차·예매·선택 버전·장수 중 하나라도 다르면 일치하지 않는다")
        void rejectsDifferentTarget(String changedField, String screeningId, String bookingId,
                                    long selectionVersion, int quantity) {
            Hold hold = new Hold("H-01", target);
            HoldTarget differentTarget = new HoldTarget(screeningId, bookingId, selectionVersion,
                    new TicketQuantity(quantity));

            assertFalse(hold.matches(differentTarget));
        }
    }
}
