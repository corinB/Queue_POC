package com.example.ticketing.availability.reservation.presentation;

import com.example.ticketing.availability.reservation.application.CheckoutFlow;
import com.example.ticketing.availability.reservation.application.PurchaseFailure;
import com.example.ticketing.availability.reservation.application.PurchaseRepository;
import com.example.ticketing.availability.reservation.application.PurchaseRepository.Purchase;
import com.example.ticketing.availability.reservation.application.PurchaseWork.ApprovalAttempt;
import com.example.ticketing.availability.reservation.application.ReservationOrders;
import com.example.ticketing.availability.reservation.domain.model.CancellationRequest;
import com.example.ticketing.availability.reservation.domain.model.Reservation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
class ReservationController {
    private static final String ROUTE = "/api/v1/reservations/{id}";
    private static final String BUYER = "X-Buyer-Id";
    private static final String REQUEST_KEY = "Idempotency-Key";

    private final ReservationOrders orders;
    private final CheckoutFlow checkout;
    private final PurchaseRepository purchases;
    private final Clock clock;

    @GetMapping(ROUTE)
    Map<String, Object> reservation(@PathVariable String id, @RequestHeader(BUYER) String buyer) {
        return reservationView(orders.owned(id, buyer));
    }

    @PutMapping(ROUTE + "/selection")
    SelectionView select(@PathVariable String id, @RequestHeader(BUYER) String buyer,
                         @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody SelectionInput input) {
        var selected = orders.changeSelection(id, buyer, key, input.expectedSelectionVersion(), input.quantity());
        return selectionView(orders.owned(id, buyer).reservation(), selected);
    }

    @PostMapping(ROUTE + "/holds")
    ResponseEntity<HoldView> hold(@PathVariable String id, @RequestHeader(BUYER) String buyer,
                                  @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody HoldInput input) {
        var held = orders.hold(id, buyer, key, input.selectionVersion());
        return ResponseEntity.status(held.replay() ? 200 : 201).body(holdView(orders.owned(id, buyer).reservation()));
    }

    @PostMapping(ROUTE + "/payment-attempts")
    ResponseEntity<Map<String, Object>> pay(@PathVariable String id, @RequestHeader(BUYER) String buyer,
                                             @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody PaymentInput input) {
        var attempt = checkout.beginPayment(id, buyer, key, input.pgPaymentKey());
        var body = paymentView(orders.owned(id, buyer).reservation(), attempt);
        return paymentPending(body) ? ResponseEntity.accepted().location(paymentLocation(id, attempt.attemptId())).body(body)
                : ResponseEntity.ok(body);
    }

    @GetMapping(ROUTE + "/payment-attempts/{attemptId}")
    Map<String, Object> payment(@PathVariable String id, @PathVariable String attemptId,
                                @RequestHeader(BUYER) String buyer) {
        return paymentView(orders.owned(id, buyer).reservation(), checkout.attempt(id, buyer, attemptId));
    }

    @PostMapping(ROUTE + "/abandonment")
    ResponseEntity<?> abandon(@PathVariable String id, @RequestHeader(BUYER) String buyer,
                              @RequestHeader(REQUEST_KEY) String key) {
        if (key.isBlank()) {
            throw PurchaseFailure.invalid("요청 식별자가 필요합니다");
        }
        checkout.abandon(id, buyer);
        var purchase = orders.owned(id, buyer);
        if (purchase.reservation().status() == Reservation.Status.AWAITING_APPROVAL_OUTCOME) {
            var attempt = purchase.work().activeAttempt();
            return ResponseEntity.accepted().location(paymentLocation(id, attempt.attemptId()))
                    .body(paymentView(purchase.reservation(), attempt));
        }
        return ResponseEntity.ok(reservationView(purchase));
    }

    @PostMapping(ROUTE + "/cancellation-requests")
    ResponseEntity<CancellationView> cancel(@PathVariable String id, @RequestHeader(BUYER) String buyer,
                                              @RequestHeader(REQUEST_KEY) String key) {
        boolean existing = orders.owned(id, buyer).reservation().cancellation(key).isPresent();
        var request = checkout.cancel(id, buyer, key);
        return ResponseEntity.status(existing ? 200 : 202).location(URI.create("/api/v1/reservations/" + id
                + "/cancellation-requests/" + request.refundId())).body(cancellationView(orders.owned(id, buyer), request));
    }

    @GetMapping(ROUTE + "/cancellation-requests/{refundId}")
    CancellationView cancellation(@PathVariable String id, @PathVariable String refundId,
                                   @RequestHeader(BUYER) String buyer) {
        return cancellationView(orders.owned(id, buyer), checkout.cancellation(id, buyer, refundId));
    }

    @GetMapping("/ops/v1/reservations/{id}")
    Map<String, Object> ops(@PathVariable String id, HttpServletRequest request) throws UnknownHostException {
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            throw PurchaseFailure.forbidden();
        }
        Purchase purchase = purchases.find(id).orElseThrow(PurchaseFailure::missing);
        Reservation.Snapshot state = purchase.reservation().snapshot();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reservationId", id);
        view.put("entryId", state.entryId());
        view.put("orderId", state.orderId());
        view.put("observedAt", clock.instant());
        purchase.reservation().hold().ifPresent(hold -> view.put("holdId", hold.holdId()));
        purchase.reservation().currentCancellation().ifPresent(cancel -> view.put("refundId", cancel.refundId()));
        view.put("steps", List.of(new OpsStep("RESERVATION", true), new OpsStep("SALE", state.saleConfirmed()),
                new OpsStep("HOLD_CONSUMPTION", state.holdConsumed()), new OpsStep("ISSUANCE", state.issuedQuantity() > 0),
                new OpsStep("HOLD_RELEASE", state.holdReleased()), new OpsStep("SLOT_RETURN", state.checkoutFinished()),
                new OpsStep("REFUND", state.ticketsCancelled() != null), new OpsStep("CANCELLATION", state.ticketsCancelled() != null),
                new OpsStep("STOCK_RESTORE", state.saleRestored()),
                new OpsStep("AVAILABILITY_UPDATE", state.saleRestored() && !purchase.work().restorationPending())));
        return view;
    }

    @ExceptionHandler(PurchaseFailure.class)
    ResponseEntity<Map<String, String>> failure(PurchaseFailure failure) {
        return ResponseEntity.status(failure.status()).body(Map.of("code", failure.code(), "message", failure.getMessage()));
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<Map<String, String>> concurrentChange() {
        return ResponseEntity.status(409).body(Map.of("code", "CONCURRENT_UPDATE", "message", "예매 상태를 다시 확인해 주세요"));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<Map<String, String>> missingHeader(MissingRequestHeaderException exception) {
        return failure(BUYER.equals(exception.getHeaderName()) ? PurchaseFailure.forbidden()
                : PurchaseFailure.invalid("필수 요청 식별자가 필요합니다"));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    ResponseEntity<Map<String, String>> invalidBody() {
        return failure(PurchaseFailure.invalid("요청 본문을 확인해 주세요"));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> storageUnavailable() {
        return failure(PurchaseFailure.unavailable());
    }

    private Map<String, Object> reservationView(Purchase purchase) {
        var reservation = purchase.reservation();
        var quantities = orders.quantities(reservation.screeningId());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reservationId", reservation.reservationId());
        view.put("screeningId", reservation.screeningId());
        view.put("entryId", reservation.entryId());
        view.put("orderId", reservation.orderId());
        view.put("admittedAt", reservation.admittedAt());
        view.put("purchaseDeadline", reservation.purchaseDeadline().value());
        view.put("observedAt", clock.instant());
        view.put("availableQuantity", quantities.available());
        view.put("maximumAfterReturns", quantities.maximumAfterReturns());
        view.put("status", reservationStatus(purchase));
        view.put("issuedQuantity", reservation.issuedQuantity());
        view.put("validQuantity", reservation.validTicketQuantity());
        view.put("cancellationDeadline", reservation.cancellationDeadline());
        reservation.selection().ifPresent(s -> view.put("selection", selectionView(reservation,
                new ReservationOrders.Selection(s.version(), s.quantity()))));
        reservation.hold().ifPresent(h -> view.put("hold", holdView(reservation)));
        reservation.currentCancellation().ifPresent(c -> view.put("cancellationRequest", cancellationView(purchase, c)));
        return view;
    }

    private static String reservationStatus(Purchase purchase) {
        var reservation = purchase.reservation();
        return switch (reservation.status()) {
            case QUANTITY_UNSELECTED, QUANTITY_SELECTED -> "PURCHASING";
            case FULLY_HELD -> purchase.work().activeAttempt() == null || "NOT_SENT".equals(purchase.work().activeAttempt().status())
                    ? "PURCHASING" : "CONFIRMING_PAYMENT";
            case AWAITING_APPROVAL_OUTCOME -> "CONFIRMING_PAYMENT";
            case CONFIRMED -> reservation.issuedQuantity() == 0 ? "ISSUANCE_PENDING" : "ISSUED";
            default -> reservation.status().name();
        };
    }

    private Map<String, Object> paymentView(Reservation reservation, ApprovalAttempt attempt) {
        String status = switch (attempt.status()) {
            case "APPROVED" -> reservation.issuedQuantity() > 0 ? "ISSUED" : "ISSUANCE_PENDING";
            case "READY" -> "ACCEPTED";
            case "ACCEPTED", "NOT_SENT", "DECLINED", "CONFIRMING_TRANSMISSION" -> attempt.status();
            default -> "CONFIRMING_PAYMENT";
        };
        String next = switch (status) {
            case "ISSUED", "DECLINED" -> "VIEW_RESERVATION";
            case "NOT_SENT" -> reservation.purchaseDeadline().hasElapsedAt(clock.instant())
                    ? "VIEW_RESERVATION" : "CLICK_AGAIN_BEFORE_DEADLINE";
            default -> "POLL";
        };
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reservationId", reservation.reservationId());
        view.put("orderId", reservation.orderId());
        view.put("attemptId", attempt.attemptId());
        view.put("amountInWon", reservation.orderTotal().orElseThrow().won());
        view.put("observedAt", clock.instant());
        view.put("statusUrl", paymentLocation(reservation.reservationId(), attempt.attemptId()));
        view.put("status", status);
        view.put("nextAction", next);
        if ("ISSUED".equals(status)) {
            view.put("issuedQuantity", reservation.issuedQuantity());
        }
        return view;
    }

    private static boolean paymentPending(Map<String, Object> view) {
        return "POLL".equals(view.get("nextAction"));
    }

    private static URI paymentLocation(String id, String attemptId) {
        return URI.create("/api/v1/reservations/" + id + "/payment-attempts/" + attemptId);
    }

    private static SelectionView selectionView(Reservation reservation, ReservationOrders.Selection selected) {
        return new SelectionView(reservation.reservationId(), selected.quantity(), selected.version(), selected.amountInWon(),
                reservation.purchaseDeadline().value());
    }

    private static HoldView holdView(Reservation reservation) {
        var hold = reservation.hold().orElseThrow();
        return new HoldView(hold.holdId(), reservation.reservationId(), reservation.orderId(), hold.quantity(),
                hold.selectionVersion(), reservation.orderTotal().orElseThrow().won(), reservation.purchaseDeadline().value());
    }

    private CancellationView cancellationView(Purchase purchase, CancellationRequest request) {
        String status = switch (request.status()) {
            case REQUESTED -> "WAITING_FOR_ISSUANCE";
            case REFUND_PENDING -> "UNKNOWN".equals(purchase.work().refundStatuses().get(request.refundId()))
                    ? "REFUND_UNKNOWN" : "REFUND_PENDING";
            case DECLINED -> "REFUND_DECLINED";
            case APPROVED -> "CANCELLED";
        };
        return new CancellationView(purchase.reservation().reservationId(), request.refundId(), request.requestedAt(), clock.instant(), status);
    }

    record SelectionInput(@NotNull Integer quantity, @NotNull @PositiveOrZero Long expectedSelectionVersion) { }
    record HoldInput(@NotNull @Positive Long selectionVersion) { }
    record PaymentInput(@NotBlank String pgPaymentKey) { }
    record SelectionView(String reservationId, int quantity, long selectionVersion, long amountInWon, Instant purchaseDeadline) { }
    record HoldView(String holdId, String reservationId, String orderId, int quantity, long selectionVersion,
                    int amountInWon, Instant purchaseDeadline) { }
    record CancellationView(String reservationId, String refundId, Instant acceptedAt, Instant observedAt, String status) { }
    record OpsStep(String name, String status) {
        OpsStep(String name, boolean completed) { this(name, completed ? "COMPLETED" : "PENDING"); }
    }
}
