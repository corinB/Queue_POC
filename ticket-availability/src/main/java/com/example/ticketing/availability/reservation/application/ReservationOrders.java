package com.example.ticketing.availability.reservation.application;

import com.example.ticketing.availability.admission.application.AdmittedEntry;
import com.example.ticketing.availability.admission.application.AdmittedEntryReader;
import com.example.ticketing.availability.inventory.application.StockInventory;
import com.example.ticketing.availability.inventory.application.TicketStockSales;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import com.example.ticketing.availability.reservation.application.PurchaseRepository.Purchase;
import com.example.ticketing.availability.reservation.application.PurchaseWork.HoldRequest;
import com.example.ticketing.availability.reservation.application.PurchaseWork.SelectionReceipt;
import com.example.ticketing.availability.reservation.domain.model.Reservation;
import com.example.ticketing.availability.reservation.domain.vo.OrderTotal;
import com.example.ticketing.availability.reservation.domain.vo.TicketSelection;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ReservationOrders {
    private final PurchaseRepository purchases;
    private final AdmittedEntryReader admissions;
    private final StockInventory inventory;
    private final TicketStockSales sales;
    private final Clock clock;
    @Value("${ticketing.admission.mode:legacy}")
    private String admissionMode;

    public Purchase owned(String id, String buyer) {
        requireBuyer(buyer);
        Purchase existing = purchases.find(id).orElse(null);
        if (existing != null) {
            requireOwner(buyer, existing.buyerId());
            return existing;
        }
        if ("split".equals(admissionMode)) {
            throw PurchaseFailure.missing();
        }
        AdmittedEntry entry = admissions.findAdmittedEntry(id).orElseThrow(PurchaseFailure::missing);
        requireOwner(buyer, entry.buyerId());
        purchases.initialize(entry);
        return purchases.find(id).orElseThrow(PurchaseFailure::missing);
    }

    public Quantities quantities(String screeningId) {
        int available = inventory.balance(screeningId).available().value();
        int maximum = sales.unsold(screeningId) + purchases.pendingReturns(screeningId);
        return new Quantities(available, maximum);
    }

    public Selection changeSelection(String id, String buyer, String key, long expected, int quantity) {
        requireKey(key);
        if (expected < 0 || !TicketSelection.allowsQuantity(quantity)) {
            throw PurchaseFailure.invalid("선택 버전과 1~19장 사이의 장수를 확인해 주세요");
        }
        Purchase prior = owned(id, buyer);
        int maximum = quantities(prior.reservation().screeningId()).maximumAfterReturns();
        return purchases.update(id, purchase -> {
            Reservation reservation = purchase.reservation();
            SelectionReceipt recorded = purchase.work().selections().get(key);
            if (recorded != null) {
                if (recorded.expectedVersion() != expected || recorded.quantity() != quantity) {
                    throw keyConflict();
                }
                return new Selection(recorded.selectedVersion(), quantity);
            }
            if (purchase.work().pendingHoldKey() != null) {
                throw stateConflict("가예약 결과를 확인 중입니다");
            }
            if (reservation.selection().map(TicketSelection::version).orElse(0L) != expected) {
                throw staleVersion();
            }
            if (!reservation.selectTickets(expected, quantity, maximum, clock.instant())) {
                throw stateConflict("현재 예매에서 그 장수를 선택할 수 없습니다");
            }
            long selectedVersion = reservation.selection().orElseThrow().version();
            purchase.work().selections().put(key, new SelectionReceipt(expected, quantity, selectedVersion));
            return new Selection(selectedVersion, quantity);
        });
    }

    public Held hold(String id, String buyer, String key, long version) {
        requireKey(key);
        if (version < 1) {
            throw PurchaseFailure.invalid("선택 버전은 1 이상이어야 합니다");
        }
        owned(id, buyer);
        boolean replay = purchases.update(id, purchase -> beginHold(purchase, key, version));
        HoldRequest result = completeHold(id, key);
        if (!"HELD".equals(result.result())) {
            throw switch (result.result()) {
                case "INSUFFICIENT" -> PurchaseFailure.conflict("INSUFFICIENT_STOCK", "선택한 장수를 모두 확보할 수 없습니다");
                case "EXPIRED" -> stateConflict("예매 구매 기한이 지났습니다");
                default -> PurchaseFailure.unavailable();
            };
        }
        return new Held(result, replay);
    }

    private boolean beginHold(Purchase purchase, String key, long version) {
        HoldRequest recorded = purchase.work().holds().get(key);
        if (recorded != null) {
            if (recorded.selectionVersion() != version) {
                throw keyConflict();
            }
            return true;
        }
        Reservation reservation = purchase.reservation();
        TicketSelection current = reservation.selection().orElseThrow(ReservationOrders::staleVersion);
        if (current.version() != version) {
            throw staleVersion();
        }
        if (reservation.status() != Reservation.Status.QUANTITY_SELECTED || purchase.work().pendingHoldKey() != null
                || reservation.purchaseDeadline().hasElapsedAt(clock.instant())) {
            throw stateConflict("현재 예매에서 전량 선점을 시작할 수 없습니다");
        }
        purchase.work().holds().put(key, new HoldRequest(UUID.randomUUID().toString(), version, current.quantity(), null));
        purchase.work(purchase.work().pendingHold(key));
        return false;
    }

    HoldRequest completeHold(String id, String key) {
        Purchase before = purchases.find(id).orElseThrow(PurchaseFailure::missing);
        HoldRequest request = before.work().holds().get(key);
        if (request.result() != null) {
            return request;
        }
        Reservation reservation = before.reservation();
        HoldTarget target = new HoldTarget(reservation.screeningId(), id, request.selectionVersion(),
                new TicketQuantity(request.quantity()));
        StockInventory.HoldDecision decision = inventory.hold(request.holdId(), target, reservation.purchaseDeadline().value());
        return purchases.update(id, purchase -> {
            HoldRequest actual = purchase.work().holds().get(key);
            if (actual.result() != null) {
                return actual;
            }
            if (decision.outcome() == StockInventory.HoldOutcome.HELD) {
                var evidence = new Reservation.HoldEvidence(actual.holdId(), target.screeningId(), id,
                        target.selectionVersion(), actual.quantity());
                if (!purchase.reservation().confirmHold(evidence, decision.heldAt())) {
                    throw new IllegalStateException("전량 확보 근거와 최초 선택이 일치하지 않습니다");
                }
            }
            HoldRequest completed = actual.completed(decision.outcome().name());
            purchase.work().holds().put(key, completed);
            purchase.work(purchase.work().pendingHold(null));
            return completed;
        });
    }

    static void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw PurchaseFailure.invalid("요청 식별자가 필요합니다");
        }
    }

    static void requireBuyer(String buyer) {
        if (buyer == null || buyer.isBlank()) {
            throw PurchaseFailure.forbidden();
        }
    }

    private static void requireOwner(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw PurchaseFailure.missing();
        }
    }

    private static PurchaseFailure staleVersion() {
        return PurchaseFailure.conflict("STALE_SELECTION_VERSION", "현재 선택 버전이 달라졌습니다");
    }

    static PurchaseFailure stateConflict(String message) {
        return PurchaseFailure.conflict("STATE_CONFLICT", message);
    }

    static PurchaseFailure keyConflict() {
        return PurchaseFailure.conflict("IDEMPOTENCY_CONFLICT", "같은 키로 접수한 요청의 입력이 다릅니다");
    }

    public record Selection(long version, int quantity) {
        public long amountInWon() { return OrderTotal.forSelection(new TicketSelection(version, quantity)).won(); }
    }

    public record Held(HoldRequest request, boolean replay) {
    }

    public record Quantities(int available, int maximumAfterReturns) {
    }
}
