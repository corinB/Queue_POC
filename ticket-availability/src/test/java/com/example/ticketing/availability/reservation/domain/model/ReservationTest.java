package com.example.ticketing.availability.reservation.domain.model;

import com.example.ticketing.availability.reservation.domain.vo.OrderTotal;
import com.example.ticketing.availability.reservation.domain.vo.TicketSelection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.Optional;

import static com.example.ticketing.availability.reservation.domain.model.Reservation.ApprovalTransmission.NOT_SENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReservationTest {
    private static final Instant ADMITTED_AT = Instant.parse("2026-12-09T18:56:00Z");
    private static final Instant CLOSES_AT = Instant.parse("2026-12-09T19:00:00Z");
    private static final Instant BEFORE_DEADLINE = Instant.parse("2026-12-09T18:59:59Z");
    private static final Instant CANCELLATION_CLOSES_AT = Instant.parse("2026-12-09T18:50:00Z");
    private static final Reservation.SaleEvidence SALE =
            new Reservation.SaleEvidence("hold-1", "screening-1", "reservation-1", 2);

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "입장 후 5분, 2026-12-09T18:40:00Z, 2026-12-09T18:45:00Z",
            "회차 마감, 2026-12-09T18:56:00Z, 2026-12-09T19:00:00Z"
    })
    @DisplayName("구매 기한은 입장 후 5분과 회차 마감 중 이른 시각이다")
    void opensWithoutQuantityAndFixesDeadline(String reason, Instant admittedAt, Instant expectedDeadline) {
        Reservation reservation = create(admittedAt);

        assertEquals(Reservation.Status.QUANTITY_UNSELECTED, reservation.status());
        assertEquals(expectedDeadline, reservation.purchaseDeadline().value());
        assertEquals(admittedAt, reservation.admittedAt());
    }

    @Test
    @DisplayName("회차 마감 정각에는 예매를 생성할 수 없다")
    void rejectsCreationAtScreeningClose() {
        assertThrows(IllegalArgumentException.class, () -> create(CLOSES_AT));
    }

    @Test
    @DisplayName("승인 요청을 보내지 않았다면 포기 시 종료하고 기한 정각부터 만료한다")
    void abandonsOrExpiresWhenApprovalWasNotSent() {
        Reservation abandoned = create(ADMITTED_AT);
        Reservation expiring = create(ADMITTED_AT);

        abandoned.abandon(NOT_SENT);
        assertEquals(Reservation.Status.ABANDONED, abandoned.status());
        assertEquals(CLOSES_AT, abandoned.purchaseDeadline().value());

        expiring.expire(Instant.parse("2026-12-09T18:59:59Z"), NOT_SENT);
        assertEquals(Reservation.Status.QUANTITY_UNSELECTED, expiring.status());

        expiring.expire(CLOSES_AT, NOT_SENT);
        assertEquals(Reservation.Status.EXPIRED, expiring.status());
        assertEquals(CLOSES_AT, expiring.purchaseDeadline().value());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Reservation.ApprovalTransmission.class, names = {"SENT", "UNKNOWN"})
    @DisplayName("승인 요청을 보냈거나 전송 여부가 불명확하면 포기나 기한 도달 뒤 결과를 기다린다")
    void waitsForApprovalOutcome(Reservation.ApprovalTransmission transmission) {
        Reservation abandoned = create(ADMITTED_AT);
        Reservation expiring = create(ADMITTED_AT);

        abandoned.abandon(transmission);
        expiring.expire(CLOSES_AT, transmission);

        assertEquals(Reservation.Status.AWAITING_APPROVAL_OUTCOME, abandoned.status());
        assertEquals(Reservation.Status.AWAITING_APPROVAL_OUTCOME, expiring.status());
        assertEquals(CLOSES_AT, abandoned.purchaseDeadline().value());
        assertEquals(CLOSES_AT, expiring.purchaseDeadline().value());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "최소 1장, 1, 1, 2026-12-09T18:59:59Z, true",
            "최대 19장, 19, 20, 2026-12-09T18:59:59Z, true",
            "0장, 0, 19, 2026-12-09T18:59:59Z, false",
            "20장, 20, 20, 2026-12-09T18:59:59Z, false",
            "반환 후 최대 초과, 3, 2, 2026-12-09T18:59:59Z, false",
            "기한 정각, 1, 19, 2026-12-09T19:00:00Z, false"
    })
    @DisplayName("구매 기한 전에 1~19장 및 반환 후 최대 수량을 지켜 처음 선택한다")
    void selectsWithinTimeAndQuantityLimits(String reason, int quantity, int maximum, Instant now, boolean accepted) {
        Reservation reservation = create(ADMITTED_AT);

        assertEquals(accepted, reservation.selectTickets(0, quantity, maximum, now));

        assertEquals(accepted
                        ? Reservation.Status.QUANTITY_SELECTED : Reservation.Status.QUANTITY_UNSELECTED,
                reservation.status());
        assertEquals(accepted, reservation.selection().isPresent());
        assertEquals(CLOSES_AT, reservation.purchaseDeadline().value());
    }

    @Test
    @DisplayName("실제 장수 변경만 새 선택 번호를 부여하고 이전 버전의 변경 요청은 무시한다")
    void versionsActualQuantityChangesAndPricesCurrentSelection() {
        Reservation reservation = create(ADMITTED_AT);
        assertTrue(reservation.selectTickets(0, 1, 3, BEFORE_DEADLINE));
        assertSelection(reservation, 1, 1, 10_000);

        assertTrue(reservation.selectTickets(1, 1, 3, BEFORE_DEADLINE));
        assertSelection(reservation, 1, 1, 10_000);

        assertTrue(reservation.selectTickets(1, 3, 3, BEFORE_DEADLINE));
        assertSelection(reservation, 2, 3, 30_000);
        assertFalse(reservation.selectTickets(1, 2, 3, BEFORE_DEADLINE));
        assertFalse(reservation.selectTickets(2, 2, 3, CLOSES_AT));
        assertSelection(reservation, 2, 3, 30_000);

        assertTrue(reservation.selectTickets(2, 1, 3, BEFORE_DEADLINE));
        assertSelection(reservation, 3, 1, 10_000);
    }

    @Test
    @DisplayName("현재 선택을 전량 확보한 같은 회차의 예매만 가예약을 확정하고 이후 수량 변경을 막는다")
    void confirmsOnlyFullHoldForCurrentSelection() {
        Reservation reservation = create(ADMITTED_AT);
        assertTrue(reservation.selectTickets(0, 2, 3, BEFORE_DEADLINE));
        assertTrue(reservation.selectTickets(1, 3, 3, BEFORE_DEADLINE));
        assertTrue(reservation.selectTickets(2, 2, 3, BEFORE_DEADLINE));

        assertFalse(reservation.confirmHold(new Reservation.HoldEvidence(
                "old-hold", "screening-1", "reservation-1", 1, 2), BEFORE_DEADLINE));
        assertFalse(reservation.confirmHold(new Reservation.HoldEvidence(
                "wrong-screening", "screening-2", "reservation-1", 3, 2), BEFORE_DEADLINE));
        assertFalse(reservation.confirmHold(new Reservation.HoldEvidence(
                "wrong-reservation", "screening-1", "reservation-2", 3, 2), BEFORE_DEADLINE));
        assertFalse(reservation.confirmHold(new Reservation.HoldEvidence(
                "partial-hold", "screening-1", "reservation-1", 3, 1), BEFORE_DEADLINE));
        assertEquals(Reservation.Status.QUANTITY_SELECTED, reservation.status());
        assertTrue(reservation.hold().isEmpty());
        assertSelection(reservation, 3, 2, 20_000);

        var hold = new Reservation.HoldEvidence("hold-1", "screening-1", "reservation-1", 3, 2);
        assertFalse(reservation.confirmHold(hold, CLOSES_AT));
        assertTrue(reservation.confirmHold(hold, BEFORE_DEADLINE));
        assertEquals(Reservation.Status.FULLY_HELD, reservation.status());
        assertEquals(Optional.of(hold), reservation.hold());
        assertFalse(reservation.selectTickets(3, 1, 3, BEFORE_DEADLINE));
        assertSelection(reservation, 3, 2, 20_000);
    }

    @ParameterizedTest
    @CsvSource({
            "true, NOT_SENT, EXPIRED",
            "false, UNKNOWN, AWAITING_APPROVAL_OUTCOME",
            "true, SENT, AWAITING_APPROVAL_OUTCOME"
    })
    @DisplayName("선택·선점 상태도 구매 기한에 전송 근거를 따르고 가예약 ID를 보존한다")
    void appliesExpiryRulesAfterSelection(boolean held, Reservation.ApprovalTransmission transmission,
                                         Reservation.Status expectedStatus) {
        Reservation reservation = create(ADMITTED_AT);
        assertTrue(reservation.selectTickets(0, 2, 3, BEFORE_DEADLINE));
        var hold = new Reservation.HoldEvidence("hold-1", "screening-1", "reservation-1", 1, 2);
        if (held) {
            assertTrue(reservation.confirmHold(hold, BEFORE_DEADLINE));
        }

        reservation.expire(CLOSES_AT, transmission);

        assertEquals(expectedStatus, reservation.status());
        assertEquals(CLOSES_AT, reservation.purchaseDeadline().value());
        assertEquals(held ? Optional.of(hold) : Optional.empty(), reservation.hold());
    }

    private static void assertSelection(Reservation reservation, long version, int quantity, int total) {
        assertEquals(Optional.of(new TicketSelection(version, quantity)), reservation.selection());
        assertEquals(Optional.of(new OrderTotal(total)), reservation.orderTotal());
    }

    @ParameterizedTest(name = "판매 확인이 먼저인 경우: {0}")
    @CsvSource({"true", "false"})
    @DisplayName("승인과 판매를 모두 확인한 뒤 전량을 한 번 발급하고 결제 종료는 독립적으로 완료한다")
    void issuesOnceAfterBothConfirmations(boolean saleFirst) {
        Reservation reservation = heldReservation();
        var approval = approval("order-1", SALE, 20_000, Reservation.ApprovalOutcome.APPROVED);

        assertFalse(reservation.confirmHoldConsumed(SALE));
        if (saleFirst) {
            assertTrue(reservation.confirmSale(SALE));
        } else {
            assertTrue(reservation.recordApproval(approval));
            assertEquals(Optional.of(SALE), reservation.saleToConfirm());
        }
        assertFalse(reservation.issueTickets());
        assertEquals(0, reservation.issuedQuantity());

        if (saleFirst) {
            assertTrue(reservation.recordApproval(approval));
            assertTrue(reservation.issueTickets());
            assertTrue(reservation.confirmCheckoutFinished("entry-1", "screening-1"));
        } else {
            assertTrue(reservation.confirmSale(SALE));
            assertTrue(reservation.confirmCheckoutFinished("entry-1", "screening-1"));
            assertTrue(reservation.issueTickets());
        }
        assertEquals(Optional.of(SALE), reservation.holdToConsume());
        assertTrue(reservation.confirmHoldConsumed(SALE));
        assertTrue(reservation.holdToConsume().isEmpty());
        assertFalse(reservation.issueTickets());
        assertFalse(reservation.confirmCheckoutFinished("entry-1", "screening-1"));
        assertEquals(2, reservation.issuedQuantity());
        assertEquals(2, reservation.validTicketQuantity());
    }

    @Test
    @DisplayName("다른 주문·금액·가예약과 승인에 반대되는 거절 근거는 확정 결과를 바꾸지 못한다")
    void rejectsConflictingPurchaseEvidence() {
        Reservation reservation = heldReservation();
        var wrongHold = new Reservation.SaleEvidence("old-hold", "screening-1", "reservation-1", 2);
        var approved = Reservation.ApprovalOutcome.APPROVED;

        assertFalse(reservation.recordApproval(approval("another-order", SALE, 20_000, approved)));
        assertFalse(reservation.recordApproval(approval("order-1", SALE, 10_000, approved)));
        assertFalse(reservation.recordApproval(approval("order-1", wrongHold, 20_000, approved)));
        assertFalse(reservation.confirmSale(wrongHold));
        assertEquals(Reservation.Status.FULLY_HELD, reservation.status());
        assertTrue(reservation.recordApproval(approval("order-1", SALE, 20_000, approved)));
        assertTrue(reservation.confirmSale(SALE));
        assertTrue(reservation.issueTickets());

        assertFalse(reservation.recordApproval(
                approval("order-1", SALE, 20_000, Reservation.ApprovalOutcome.DECLINED)));
        assertTrue(reservation.holdToRelease().isEmpty());
        assertEquals(Reservation.Status.CONFIRMED, reservation.status());
        assertEquals(2, reservation.validTicketQuantity());
    }

    @Test
    @DisplayName("미확인 뒤 최초 미전송이 확실하면 종료하고 실제 가예약만 해제할 수 있다")
    void releasesOnlyActualHoldWhenNeverSent() {
        Reservation noHold = create(ADMITTED_AT);
        noHold.abandon(NOT_SENT);
        assertTrue(noHold.holdToRelease().isEmpty());

        Reservation reservation = heldReservation();
        reservation.abandon(Reservation.ApprovalTransmission.UNKNOWN);
        assertEquals(Reservation.Status.AWAITING_APPROVAL_OUTCOME, reservation.status());
        assertTrue(reservation.holdToRelease().isEmpty());
        reservation.expire(CLOSES_AT, NOT_SENT);

        assertEquals(Reservation.Status.EXPIRED, reservation.status());
        assertEquals(Optional.of(SALE), reservation.holdToRelease());
        assertTrue(reservation.confirmHoldReleased(SALE));
        assertTrue(reservation.holdToRelease().isEmpty());
    }

    @Test
    @DisplayName("전송을 확인한 주문은 미전송 통지로 조기 해제하지 않고 원거절 확인으로 종료한다")
    void protectsActuallySentHoldUntilDeclineIsConfirmed() {
        Reservation reservation = heldReservation();
        reservation.expire(CLOSES_AT, Reservation.ApprovalTransmission.SENT);
        reservation.abandon(NOT_SENT);

        assertEquals(Reservation.Status.AWAITING_APPROVAL_OUTCOME, reservation.status());
        assertTrue(reservation.holdToRelease().isEmpty());
        assertTrue(reservation.recordApproval(
                approval("order-1", SALE, 20_000, Reservation.ApprovalOutcome.DECLINED)));
        assertEquals(Reservation.Status.DECLINED, reservation.status());
        assertEquals(Optional.of(SALE), reservation.holdToRelease());
        assertFalse(reservation.confirmSale(SALE));
        assertFalse(reservation.issueTickets());
    }

    private static Reservation heldReservation() {
        return heldReservation(ADMITTED_AT, BEFORE_DEADLINE);
    }

    private static Reservation heldReservation(Instant admittedAt, Instant heldAt) {
        Reservation reservation = create(admittedAt);
        assertTrue(reservation.selectTickets(0, 2, 2, heldAt));
        assertTrue(reservation.confirmHold(new Reservation.HoldEvidence(
                SALE.holdId(), SALE.screeningId(), SALE.reservationId(), 1, SALE.quantity()), heldAt));
        return reservation;
    }

    @Test
    @DisplayName("취소 마감 정각 접수는 발급 지연 뒤에도 최초 시각과 환불 ID 및 원승인 전액을 보존한다")
    void preservesCancellationReceivedAtCutoffUntilTicketsAreIssued() {
        Reservation reservation = confirmedReservation();
        var accepted = new CancellationRequest("cancel-1", "refund-1", CANCELLATION_CLOSES_AT,
                CancellationRequest.Status.REQUESTED);

        assertEquals(Optional.of(accepted),
                reservation.requestCancellation("cancel-1", "refund-1", CANCELLATION_CLOSES_AT));
        assertTrue(reservation.refundToRequest().isEmpty());
        assertTrue(reservation.requestCancellation("cancel-2", "refund-2", CANCELLATION_CLOSES_AT).isEmpty());
        assertEquals(0, reservation.validTicketQuantity());

        assertTrue(reservation.issueTickets());
        assertEquals(Optional.of(accepted), reservation.requestCancellation(
                "cancel-1", "unused-refund", CANCELLATION_CLOSES_AT.plusSeconds(2)));
        var refund = refund("refund-1");
        assertEquals(Optional.of(refund), reservation.refundToRequest());
        assertEquals(Optional.of(new Reservation.RefundTiming(CANCELLATION_CLOSES_AT, CANCELLATION_CLOSES_AT)),
                reservation.refundTiming());
        assertTrue(reservation.confirmRefundRequested(refund));
        assertTrue(reservation.refundToRequest().isEmpty());
        assertEquals(2, reservation.validTicketQuantity());
    }

    @Test
    @DisplayName("취소 마감 정각 직후의 첫 접수는 거절하고 발급된 표를 유지한다")
    void rejectsFirstCancellationAfterCutoff() {
        Reservation reservation = confirmedReservation();
        assertTrue(reservation.issueTickets());

        assertTrue(reservation.requestCancellation(
                "cancel-1", "refund-1", CANCELLATION_CLOSES_AT.plusNanos(1)).isEmpty());

        assertTrue(reservation.currentCancellation().isEmpty());
        assertTrue(reservation.refundToRequest().isEmpty());
        assertEquals(2, reservation.validTicketQuantity());
    }

    @Test
    @DisplayName("미결 환불은 재신청을 막고 원거절 뒤 새 신청만 진행한다")
    void allowsNewCancellationAfterDeclineWithoutChangingOldHistory() {
        Reservation reservation = confirmedReservation();
        assertTrue(reservation.issueTickets());
        Instant firstRequestedAt = CANCELLATION_CLOSES_AT.minusSeconds(120);
        Instant secondRequestedAt = CANCELLATION_CLOSES_AT.minusSeconds(60);
        var firstRefund = refund("refund-1");
        var secondRefund = refund("refund-2");
        assertTrue(reservation.requestCancellation("cancel-1", "refund-1", firstRequestedAt).isPresent());
        assertTrue(reservation.confirmRefundRequested(firstRefund));
        assertTrue(reservation.requestCancellation("cancel-2", "refund-2", secondRequestedAt).isEmpty());

        assertTrue(reservation.recordRefundDeclined(firstRefund));
        assertTrue(reservation.requestCancellation("cancel-2", "refund-1", secondRequestedAt).isEmpty());
        assertTrue(reservation.requestCancellation("cancel-2", "refund-2", secondRequestedAt).isPresent());
        assertTrue(reservation.confirmRefundRequested(secondRefund));

        var declined = new CancellationRequest(
                "cancel-1", "refund-1", firstRequestedAt, CancellationRequest.Status.DECLINED);
        assertEquals(Optional.of(declined),
                reservation.requestCancellation("cancel-1", "refund-1", CANCELLATION_CLOSES_AT.plusSeconds(1)));
        assertEquals(Optional.of(declined), reservation.cancellation("cancel-1"));
        assertFalse(reservation.recordRefundDeclined(firstRefund));
        assertEquals(Optional.of(new CancellationRequest(
                        "cancel-2", "refund-2", secondRequestedAt, CancellationRequest.Status.REFUND_PENDING)),
                reservation.currentCancellation());
        assertEquals(2, reservation.validTicketQuantity());
    }

    @Test
    @DisplayName("이전 환불이나 다른 예매·주문·금액·장수의 근거로 표를 취소할 수 없다")
    void rejectsConflictingRefundApproval() {
        Reservation reservation = reservationWithSecondRefundPending();
        var currentRefund = refund("refund-2");
        var previousRefund = refund("refund-1");

        assertFalse(reservation.cancelTicketsAfterRefundApproval(previousRefund, 2));
        assertFalse(reservation.cancelTicketsAfterRefundApproval(
                new Reservation.RefundRequest("refund-2", "other-reservation", "order-1", new OrderTotal(20_000)), 2));
        assertFalse(reservation.cancelTicketsAfterRefundApproval(
                new Reservation.RefundRequest("refund-2", "reservation-1", "other-order", new OrderTotal(20_000)), 2));
        assertFalse(reservation.cancelTicketsAfterRefundApproval(
                new Reservation.RefundRequest("refund-2", "reservation-1", "order-1", new OrderTotal(10_000)), 2));
        assertFalse(reservation.cancelTicketsAfterRefundApproval(currentRefund, 1));
        assertEquals(2, reservation.validTicketQuantity());
        assertTrue(reservation.ticketsCancelled().isEmpty());
        assertTrue(reservation.saleToRestore().isEmpty());
        assertEquals(CancellationRequest.Status.REFUND_PENDING, reservation.currentCancellation().orElseThrow().status());
    }

    @Test
    @DisplayName("현재 환불 전액 승인으로 표 전부를 취소한 뒤 발급 이력과 미완료 작업 근거를 보존한다")
    void cancelsAllTicketsAndPreservesRecoveryEvidence() {
        Reservation reservation = reservationWithSecondRefundPending();
        var currentRefund = refund("refund-2");

        assertTrue(reservation.cancelTicketsAfterRefundApproval(currentRefund, 2));

        var cancelled = new Reservation.TicketsCancelled("reservation-1", "screening-1", "hold-1", "refund-2", 2);
        assertEquals(Optional.of(cancelled), reservation.ticketsCancelled());
        assertEquals(Optional.of(cancelled), reservation.saleToRestore());
        assertFalse(reservation.cancelTicketsAfterRefundApproval(currentRefund, 2));
        assertFalse(reservation.recordRefundDeclined(refund("refund-1")));
        assertEquals(CancellationRequest.Status.APPROVED, reservation.currentCancellation().orElseThrow().status());
        assertEquals(CancellationRequest.Status.DECLINED, reservation.cancellation("cancel-1").orElseThrow().status());
        assertEquals(2, reservation.issuedQuantity());
        assertEquals(0, reservation.validTicketQuantity());
        assertFalse(reservation.issueTickets());
        assertTrue(reservation.requestCancellation("cancel-3", "refund-3", CANCELLATION_CLOSES_AT).isEmpty());
        assertTrue(reservation.checkoutFinishPending());
        assertTrue(reservation.confirmCheckoutFinished("entry-1", "screening-1"));
        assertEquals(Optional.of(SALE), reservation.holdToConsume());
        assertTrue(reservation.confirmHoldConsumed(SALE));

        assertFalse(reservation.confirmSaleRestored(
                new Reservation.TicketsCancelled("reservation-1", "screening-1", "hold-1", "refund-1", 2)));
        assertTrue(reservation.confirmSaleRestored(cancelled));
        assertTrue(reservation.saleToRestore().isEmpty());
        assertEquals(Optional.of(cancelled), reservation.ticketsCancelled());
        assertEquals(2, reservation.issuedQuantity());
        assertEquals(0, reservation.validTicketQuantity());
    }

    private static Reservation reservationWithSecondRefundPending() {
        Reservation reservation = confirmedReservation();
        assertTrue(reservation.issueTickets());
        var previousRefund = refund("refund-1");
        Instant requestedAt = CANCELLATION_CLOSES_AT.minusSeconds(60);
        assertTrue(reservation.requestCancellation("cancel-1", "refund-1", requestedAt.minusSeconds(60)).isPresent());
        assertTrue(reservation.confirmRefundRequested(previousRefund));
        assertTrue(reservation.recordRefundDeclined(previousRefund));
        assertTrue(reservation.requestCancellation("cancel-2", "refund-2", requestedAt).isPresent());
        assertTrue(reservation.confirmRefundRequested(refund("refund-2")));
        return reservation;
    }

    private static Reservation confirmedReservation() {
        Reservation reservation = heldReservation(
                CANCELLATION_CLOSES_AT.minusSeconds(240), CANCELLATION_CLOSES_AT.minusSeconds(180));
        assertTrue(reservation.recordApproval(approval("order-1", SALE, 20_000, Reservation.ApprovalOutcome.APPROVED)));
        assertTrue(reservation.confirmSale(SALE));
        return reservation;
    }

    private static Reservation.RefundRequest refund(String refundId) {
        return new Reservation.RefundRequest(refundId, "reservation-1", "order-1", new OrderTotal(20_000));
    }

    private static Reservation.ApprovalEvidence approval(
            String orderId, Reservation.SaleEvidence sale, int won, Reservation.ApprovalOutcome outcome) {
        return new Reservation.ApprovalEvidence(orderId, sale, new OrderTotal(won), outcome);
    }

    private static Reservation create(Instant admittedAt) {
        return Reservation.create("reservation-1", "entry-1", "screening-1", "order-1", admittedAt, CLOSES_AT);
    }
}
