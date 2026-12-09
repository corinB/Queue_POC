package com.example.ticketing.availability.reservation.domain.model;

import com.example.ticketing.availability.reservation.domain.vo.OrderTotal;
import com.example.ticketing.availability.reservation.domain.vo.PurchaseDeadline;
import com.example.ticketing.availability.reservation.domain.vo.TicketSelection;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public final class Reservation {
    private static final Duration CANCELLATION_NOTICE = Duration.ofMinutes(10);

    private final String reservationId;
    private final String entryId;
    private final String screeningId;
    private final String orderId;
    private final Instant admittedAt;
    private final Instant screeningClosesAt;
    private final PurchaseDeadline purchaseDeadline;
    private final Map<String, CancellationRequest> cancellations = new HashMap<>();
    private Status status = Status.QUANTITY_UNSELECTED;
    private TicketSelection selection;
    private HoldEvidence hold;
    private ApprovalEvidence approval;
    private boolean approvalSent;
    private boolean saleConfirmed;
    private boolean holdConsumed;
    private boolean holdReleased;
    private boolean checkoutFinished;
    private int issuedQuantity;
    private String currentCancellationId;
    private TicketsCancelled ticketsCancelled;
    private boolean saleRestored;

    private Reservation(String reservationId, String entryId, String screeningId, String orderId,
                        Instant admittedAt, Instant screeningClosesAt, PurchaseDeadline purchaseDeadline) {
        this.reservationId = requireId(reservationId, "예매 ID");
        this.entryId = requireId(entryId, "신청 ID");
        this.screeningId = requireId(screeningId, "회차 ID");
        this.orderId = requireId(orderId, "주문 ID");
        this.admittedAt = admittedAt;
        this.screeningClosesAt = screeningClosesAt;
        this.purchaseDeadline = purchaseDeadline;
    }

    public static Reservation create(String reservationId, String entryId, String screeningId, String orderId,
                                     Instant admittedAt, Instant screeningClosesAt) {
        PurchaseDeadline deadline = PurchaseDeadline.fromAdmission(admittedAt, screeningClosesAt);
        return new Reservation(reservationId, entryId, screeningId, orderId, admittedAt, screeningClosesAt, deadline);
    }

    public static Reservation restore(Snapshot state) {
        Reservation reservation = new Reservation(state.reservationId(), state.entryId(), state.screeningId(),
                state.orderId(), state.admittedAt(), state.screeningClosesAt(), state.purchaseDeadline());
        reservation.status = state.status();
        reservation.selection = state.selection();
        reservation.hold = state.hold();
        reservation.approval = state.approval();
        reservation.approvalSent = state.approvalSent();
        reservation.saleConfirmed = state.saleConfirmed();
        reservation.holdConsumed = state.holdConsumed();
        reservation.holdReleased = state.holdReleased();
        reservation.checkoutFinished = state.checkoutFinished();
        reservation.issuedQuantity = state.issuedQuantity();
        reservation.currentCancellationId = state.currentCancellationId();
        reservation.cancellations.putAll(state.cancellations());
        reservation.ticketsCancelled = state.ticketsCancelled();
        reservation.saleRestored = state.saleRestored();
        return reservation;
    }

    public Snapshot snapshot() {
        return new Snapshot(reservationId, entryId, screeningId, orderId, admittedAt, screeningClosesAt, purchaseDeadline,
                status, selection, hold, approval, approvalSent, saleConfirmed, holdConsumed, holdReleased,
                checkoutFinished, issuedQuantity, currentCancellationId, cancellations, ticketsCancelled, saleRestored);
    }

    public String reservationId() {
        return reservationId;
    }

    public String entryId() {
        return entryId;
    }

    public String screeningId() {
        return screeningId;
    }

    public String orderId() {
        return orderId;
    }

    public Instant admittedAt() {
        return admittedAt;
    }

    public PurchaseDeadline purchaseDeadline() {
        return purchaseDeadline;
    }

    public Status status() {
        return status;
    }

    public Optional<TicketSelection> selection() {
        return Optional.ofNullable(selection);
    }

    public Optional<OrderTotal> orderTotal() {
        return selection().map(OrderTotal::forSelection);
    }

    public Optional<HoldEvidence> hold() {
        return Optional.ofNullable(hold);
    }

    public boolean selectTickets(long expectedVersion, int quantity, int maximumReturnableQuantity, Instant now) {
        if ((status != Status.QUANTITY_UNSELECTED && status != Status.QUANTITY_SELECTED)
                || purchaseDeadline.hasElapsedAt(now)
                || !TicketSelection.allowsQuantity(quantity)
                || quantity > maximumReturnableQuantity) {
            return false;
        }

        long currentVersion = selection == null ? 0 : selection.version();
        if (expectedVersion != currentVersion) {
            return false;
        }
        if (selection != null && selection.quantity() == quantity) {
            return true;
        }

        selection = new TicketSelection(Math.incrementExact(currentVersion), quantity);
        status = Status.QUANTITY_SELECTED;
        return true;
    }

    public boolean confirmHold(HoldEvidence evidence, Instant heldAt) {
        if (status != Status.QUANTITY_SELECTED || purchaseDeadline.hasElapsedAt(heldAt)) {
            return false;
        }
        Objects.requireNonNull(evidence, "가예약 근거는 필수입니다");
        if (!screeningId.equals(evidence.screeningId())
                || !reservationId.equals(evidence.reservationId())
                || selection.version() != evidence.selectionVersion()
                || selection.quantity() != evidence.quantity()) {
            return false;
        }

        hold = evidence;
        status = Status.FULLY_HELD;
        return true;
    }

    public boolean recordApproval(ApprovalEvidence evidence) {
        Objects.requireNonNull(evidence, "원승인 결과 근거는 필수입니다");
        if (approval != null || (status != Status.FULLY_HELD && status != Status.AWAITING_APPROVAL_OUTCOME)
                || !orderId.equals(evidence.orderId())
                || !matchesSaleTarget(evidence.target())
                || orderTotal().filter(evidence.total()::equals).isEmpty()
                || (saleConfirmed && evidence.outcome() == ApprovalOutcome.DECLINED)) {
            return false;
        }

        approval = evidence;
        status = evidence.outcome() == ApprovalOutcome.APPROVED ? Status.CONFIRMED : Status.DECLINED;
        return true;
    }

    public Optional<ApprovalEvidence> approval() {
        return Optional.ofNullable(approval);
    }

    public boolean confirmSale(SaleEvidence evidence) {
        if (saleConfirmed || (status != Status.FULLY_HELD && status != Status.AWAITING_APPROVAL_OUTCOME
                && status != Status.CONFIRMED) || !matchesSaleTarget(evidence)) {
            return false;
        }
        saleConfirmed = true;
        return true;
    }

    public Optional<SaleEvidence> saleToConfirm() {
        return status == Status.CONFIRMED && !saleConfirmed ? saleTarget() : Optional.empty();
    }

    public Optional<SaleEvidence> holdToConsume() {
        return saleConfirmed && !holdConsumed ? saleTarget() : Optional.empty();
    }

    public boolean confirmHoldConsumed(SaleEvidence evidence) {
        if (holdToConsume().filter(target -> target.equals(evidence)).isEmpty()) {
            return false;
        }
        holdConsumed = true;
        return true;
    }

    public Optional<SaleEvidence> holdToRelease() {
        return purchaseEndedWithoutSale() && !holdReleased ? saleTarget() : Optional.empty();
    }

    public boolean confirmHoldReleased(SaleEvidence evidence) {
        if (holdToRelease().filter(target -> target.equals(evidence)).isEmpty()) {
            return false;
        }
        holdReleased = true;
        return true;
    }

    public boolean checkoutFinishPending() {
        return !checkoutFinished && (purchaseEndedWithoutSale() || purchaseAndSaleConfirmed());
    }

    public boolean confirmCheckoutFinished(String entryId, String screeningId) {
        if (!checkoutFinishPending() || !this.entryId.equals(entryId) || !this.screeningId.equals(screeningId)) {
            return false;
        }
        checkoutFinished = true;
        return true;
    }

    public boolean issueTickets() {
        if (!purchaseAndSaleConfirmed() || issuedQuantity != 0) {
            return false;
        }
        issuedQuantity = hold.quantity();
        return true;
    }

    public int issuedQuantity() {
        return issuedQuantity;
    }

    public int validTicketQuantity() {
        return ticketsCancelled == null ? issuedQuantity : 0;
    }

    public Optional<CancellationRequest> requestCancellation(String requestId, String refundId, Instant requestedAt) {
        requireId(requestId, "취소 요청 ID");
        CancellationRequest existing = cancellations.get(requestId);
        if (existing != null) {
            return Optional.of(existing);
        }
        if (status != Status.CONFIRMED
                || Duration.between(requestedAt, screeningClosesAt).compareTo(CANCELLATION_NOTICE) < 0
                || currentCancellation().filter(request -> request.status() != CancellationRequest.Status.DECLINED)
                        .isPresent()) {
            return Optional.empty();
        }
        requireId(refundId, "환불 ID");
        if (cancellations.values().stream().anyMatch(request -> request.refundId().equals(refundId))) {
            return Optional.empty();
        }

        var request = new CancellationRequest(requestId, refundId, requestedAt, CancellationRequest.Status.REQUESTED);
        cancellations.put(requestId, request);
        currentCancellationId = requestId;
        return Optional.of(request);
    }

    public Optional<CancellationRequest> currentCancellation() {
        return cancellation(currentCancellationId);
    }

    public Optional<CancellationRequest> cancellation(String requestId) {
        return Optional.ofNullable(cancellations.get(requestId));
    }

    public Optional<RefundRequest> refundToRequest() {
        if (issuedQuantity == 0) {
            return Optional.empty();
        }
        return currentCancellation()
                .filter(request -> request.status() == CancellationRequest.Status.REQUESTED)
                .map(this::refundFor);
    }

    public boolean confirmRefundRequested(RefundRequest refund) {
        if (refundToRequest().filter(request -> request.equals(refund)).isEmpty()) {
            return false;
        }
        updateCurrentCancellation(CancellationRequest.Status.REFUND_PENDING);
        return true;
    }

    public boolean recordRefundDeclined(RefundRequest refund) {
        if (!matchesPendingRefund(refund)) {
            return false;
        }
        updateCurrentCancellation(CancellationRequest.Status.DECLINED);
        return true;
    }

    public Optional<RefundTiming> refundTiming() {
        return currentCancellation().map(request ->
                new RefundTiming(request.requestedAt(), cancellationDeadline()));
    }

    public Instant cancellationDeadline() {
        return screeningClosesAt.minus(CANCELLATION_NOTICE);
    }

    public boolean cancelTicketsAfterRefundApproval(RefundRequest approvedRefund, int quantity) {
        if (status != Status.CONFIRMED || issuedQuantity == 0 || issuedQuantity != quantity
                || !matchesPendingRefund(approvedRefund)) {
            return false;
        }
        ticketsCancelled = new TicketsCancelled(reservationId, screeningId, hold.holdId(),
                approvedRefund.refundId(), issuedQuantity);
        updateCurrentCancellation(CancellationRequest.Status.APPROVED);
        status = Status.CANCELLED;
        return true;
    }

    public Optional<TicketsCancelled> ticketsCancelled() {
        return Optional.ofNullable(ticketsCancelled);
    }

    public Optional<TicketsCancelled> saleToRestore() {
        return saleRestored ? Optional.empty() : ticketsCancelled();
    }

    public boolean confirmSaleRestored(TicketsCancelled evidence) {
        if (saleToRestore().filter(cancelled -> cancelled.equals(evidence)).isEmpty()) {
            return false;
        }
        saleRestored = true;
        return true;
    }

    private boolean matchesPendingRefund(RefundRequest refund) {
        return currentCancellation()
                .filter(request -> request.status() == CancellationRequest.Status.REFUND_PENDING)
                .map(this::refundFor)
                .filter(request -> request.equals(refund))
                .isPresent();
    }

    private RefundRequest refundFor(CancellationRequest request) {
        return new RefundRequest(request.refundId(), reservationId, orderId, approval.total());
    }

    private void updateCurrentCancellation(CancellationRequest.Status status) {
        CancellationRequest request = cancellations.get(currentCancellationId);
        cancellations.put(currentCancellationId, request.withStatus(status));
    }

    public void abandon(ApprovalTransmission transmission) {
        endOrAwaitApproval(Status.ABANDONED, transmission);
    }

    public void expire(Instant now, ApprovalTransmission transmission) {
        if (purchaseDeadline.hasElapsedAt(now)) {
            endOrAwaitApproval(Status.EXPIRED, transmission);
        }
    }

    private void endOrAwaitApproval(Status endedStatus, ApprovalTransmission transmission) {
        Objects.requireNonNull(transmission, "최초 승인 전송 상태는 필수입니다");
        if (status == Status.QUANTITY_UNSELECTED || status == Status.QUANTITY_SELECTED
                || status == Status.FULLY_HELD || status == Status.AWAITING_APPROVAL_OUTCOME) {
            approvalSent = approvalSent || transmission == ApprovalTransmission.SENT;
            status = transmission == ApprovalTransmission.NOT_SENT && !approvalSent && !saleConfirmed
                    ? endedStatus
                    : Status.AWAITING_APPROVAL_OUTCOME;
        }
    }

    private Optional<SaleEvidence> saleTarget() {
        if (hold == null) {
            return Optional.empty();
        }
        return Optional.of(new SaleEvidence(hold.holdId(), hold.screeningId(), hold.reservationId(), hold.quantity()));
    }

    private boolean matchesSaleTarget(SaleEvidence evidence) {
        return saleTarget().filter(target -> target.equals(evidence)).isPresent();
    }

    private boolean purchaseEndedWithoutSale() {
        return status == Status.ABANDONED || status == Status.EXPIRED || status == Status.DECLINED;
    }

    private boolean purchaseAndSaleConfirmed() {
        return saleConfirmed && approval != null && approval.outcome() == ApprovalOutcome.APPROVED;
    }

    private static String requireId(String id, String name) {
        Objects.requireNonNull(id, name + "는 필수입니다");
        if (id.isBlank()) {
            throw new IllegalArgumentException(name + "는 비어 있거나 공백일 수 없습니다");
        }
        return id;
    }

    public enum Status {
        QUANTITY_UNSELECTED, QUANTITY_SELECTED, FULLY_HELD, ABANDONED, EXPIRED, AWAITING_APPROVAL_OUTCOME,
        CONFIRMED, DECLINED, CANCELLED
    }

    public record Snapshot(String reservationId, String entryId, String screeningId, String orderId,
                           Instant admittedAt, Instant screeningClosesAt, PurchaseDeadline purchaseDeadline,
                           Status status, TicketSelection selection, HoldEvidence hold, ApprovalEvidence approval,
                           boolean approvalSent, boolean saleConfirmed, boolean holdConsumed, boolean holdReleased,
                           boolean checkoutFinished, int issuedQuantity, String currentCancellationId,
                           Map<String, CancellationRequest> cancellations, TicketsCancelled ticketsCancelled,
                           boolean saleRestored) {
        public Snapshot {
            cancellations = Map.copyOf(cancellations);
        }
    }

    public record HoldEvidence(String holdId, String screeningId, String reservationId,
                               long selectionVersion, int quantity) {
        public HoldEvidence {
            requireId(holdId, "가예약 ID");
        }
    }

    public record SaleEvidence(String holdId, String screeningId, String reservationId, int quantity) {
    }

    public record RefundRequest(String refundId, String reservationId, String orderId, OrderTotal total) {
    }

    public record RefundTiming(Instant acceptedAt, Instant refundCutoff) {
    }

    public record TicketsCancelled(String reservationId, String screeningId, String holdId,
                                   String refundId, int quantity) {
    }

    public record ApprovalEvidence(String orderId, SaleEvidence target, OrderTotal total, ApprovalOutcome outcome) {
        public ApprovalEvidence {
            Objects.requireNonNull(target, "원승인 가예약 대상은 필수입니다");
            Objects.requireNonNull(total, "원승인 금액은 필수입니다");
            Objects.requireNonNull(outcome, "원승인 결과는 필수입니다");
        }
    }

    public enum ApprovalOutcome {
        APPROVED, DECLINED
    }

    public enum ApprovalTransmission {
        NOT_SENT, SENT, UNKNOWN
    }
}
