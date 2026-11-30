package com.example.ticketing.availability.admission.domain.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdmissionPreparationTest {
    private static final AdmissionPreparation.Identity ID =
            new AdmissionPreparation.Identity("entry-31", "scr-1", "buyer-31");
    private static final Instant ADMITTED_AT = Instant.parse("2026-12-09T09:59:59Z");
    private static final Instant CLOSES_AT = Instant.parse("2026-12-09T10:00:00Z");

    @Test
    @DisplayName("준비 상태에는 확정 예매가 없고 먼저 기록된 종료는 뒤늦은 준비와 확정을 막는다")
    void closedBeforePreparation() {
        var preparation = AdmissionPreparation.prepare(ID);
        assertEquals(AdmissionPreparation.Status.PREPARED, preparation.status());
        assertTrue(preparation.confirmation().isEmpty());

        var closed = AdmissionPreparation.closed(ID);
        closed.requireIdentity(ID);
        closed.close();
        assertThrows(AdmissionPreparation.Conflict.class, () -> closed.confirm(ADMITTED_AT, ADMITTED_AT, CLOSES_AT, "res-31"));
        assertEquals(AdmissionPreparation.Status.CLOSED, closed.status());
        assertTrue(closed.confirmation().isEmpty());
    }

    @Test
    @DisplayName("마감 정각이나 이후에 처리된 최초 확정은 제출 시각이 마감 전이어도 거절한다")
    void lateFirstConfirmation() {
        var preparation = AdmissionPreparation.prepare(ID);
        for (Instant now : new Instant[]{CLOSES_AT, CLOSES_AT.plusSeconds(1)}) {
            assertThrows(AdmissionPreparation.Conflict.class, () -> preparation.confirm(ADMITTED_AT, now, CLOSES_AT, "res-31"));
        }
        assertEquals(AdmissionPreparation.Status.PREPARED, preparation.status());
        assertTrue(preparation.confirmation().isEmpty());
    }

    @Test
    @DisplayName("첫 확정 후 같은 시각은 마감 이후에도 원래 예매를 돌려주고 다른 시각과 종료를 거절한다")
    void firstConfirmationAndReplay() {
        var preparation = AdmissionPreparation.prepare(ID);
        var original = preparation.confirm(ADMITTED_AT, ADMITTED_AT, CLOSES_AT, "res-31");

        assertEquals(original, preparation.confirm(ADMITTED_AT, CLOSES_AT, CLOSES_AT, "unused"));
        assertEquals("res-31", original.reservationId());
        assertEquals(ADMITTED_AT, original.admittedAt());
        assertEquals(AdmissionPreparation.Status.ADMITTED, preparation.status());
        assertThrows(AdmissionPreparation.Conflict.class, () -> preparation.confirm(ADMITTED_AT.minusSeconds(1), CLOSES_AT, CLOSES_AT, "unused"));
        assertThrows(AdmissionPreparation.AlreadyAdmitted.class, preparation::close);
        assertEquals(original, preparation.confirmation().orElseThrow());
    }

    @Test
    @DisplayName("같은 신청에 연결된 회차나 구매자가 달라지면 충돌로 처리한다")
    void immutableIdentity() {
        var preparation = AdmissionPreparation.prepare(ID);

        assertThrows(AdmissionPreparation.Conflict.class, () -> preparation.requireIdentity(new AdmissionPreparation.Identity(
                ID.entryId(), "scr-2", ID.buyerId())));
        assertThrows(AdmissionPreparation.Conflict.class, () -> preparation.requireIdentity(new AdmissionPreparation.Identity(
                ID.entryId(), ID.screeningId(), "buyer-32")));
        preparation.requireIdentity(ID);
        assertEquals(ID, preparation.identity());
    }
}
