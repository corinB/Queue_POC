package com.example.ticketing.availability.inventory.domain.vo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("선점 대상")
class HoldTargetTest {
    @Test
    @DisplayName("회차 ID, 예매 ID, 선택 버전, 장수를 보존한다")
    void preservesTarget() {
        HoldTarget target = new HoldTarget("S-01", "B-01", 1, new TicketQuantity(3));

        assertEquals("S-01", target.screeningId());
        assertEquals("B-01", target.reservationId());
        assertEquals(1, target.selectionVersion());
        assertEquals(new TicketQuantity(3), target.quantity());
    }

    @Test
    @DisplayName("회차 ID가 없으면 거절한다")
    void rejectsMissingScreeningId() {
        assertThrows(NullPointerException.class,
                () -> new HoldTarget(null, "B-01", 1, new TicketQuantity(3)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("회차 ID가 비어 있거나 공백으로만 이루어지면 거절한다")
    void rejectsBlankScreeningId(String screeningId) {
        assertThrows(IllegalArgumentException.class,
                () -> new HoldTarget(screeningId, "B-01", 1, new TicketQuantity(3)));
    }

    @Test
    @DisplayName("예매 ID가 없으면 거절한다")
    void rejectsMissingReservationId() {
        assertThrows(NullPointerException.class,
                () -> new HoldTarget("S-01", null, 1, new TicketQuantity(3)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("예매 ID가 비어 있거나 공백으로만 이루어지면 거절한다")
    void rejectsBlankReservationId(String reservationId) {
        assertThrows(IllegalArgumentException.class,
                () -> new HoldTarget("S-01", reservationId, 1, new TicketQuantity(3)));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    @DisplayName("선택 버전이 1보다 작으면 거절한다")
    void rejectsNonPositiveSelectionVersion(long selectionVersion) {
        assertThrows(IllegalArgumentException.class,
                () -> new HoldTarget("S-01", "B-01", selectionVersion, new TicketQuantity(3)));
    }

    @Test
    @DisplayName("선점 장수가 없으면 거절한다")
    void rejectsMissingQuantity() {
        assertThrows(NullPointerException.class, () -> new HoldTarget("S-01", "B-01", 1, null));
    }

    @Test
    @DisplayName("선점 장수가 0이면 거절한다")
    void rejectsZeroQuantity() {
        assertThrows(IllegalArgumentException.class,
                () -> new HoldTarget("S-01", "B-01", 1, TicketQuantity.ZERO));
    }
}
