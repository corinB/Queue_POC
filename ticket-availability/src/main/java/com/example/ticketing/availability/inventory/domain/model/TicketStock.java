package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldResult;
import com.example.ticketing.availability.inventory.domain.vo.HoldResult.Status;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class TicketStock {
    private final String screeningId;
    private StockBalance balance;
    private final Map<String, Hold> holdsById = new HashMap<>();
    private final Map<String, String> holdIdsByReturnId = new HashMap<>();
    private final Set<SelectionKey> heldSelections = new HashSet<>();

    private TicketStock(String screeningId, StockBalance balance) {
        this.screeningId = screeningId;
        this.balance = balance;
    }

    public static TicketStock open(String screeningId, TicketQuantity total) {
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (screeningId.isBlank()) {
            throw new IllegalArgumentException("회차 ID는 비어 있거나 공백일 수 없습니다");
        }

        return new TicketStock(screeningId, StockBalance.initial(total));
    }

    public String screeningId() {
        return screeningId;
    }

    public StockBalance balance() {
        return balance;
    }

    public HoldResult holdAll(String holdId, HoldTarget target) {
        Hold requestedHold = new Hold(holdId, target);
        if (!screeningId.equals(target.screeningId())) {
            return HoldResult.CONFLICT;
        }

        Hold originalHold = holdsById.get(holdId);
        if (originalHold != null) {
            if (originalHold.matches(target)) {
                return new HoldResult(Status.ALREADY_HELD, originalHold.holdId(), originalHold.target());
            }
            return HoldResult.CONFLICT;
        }

        SelectionKey selection = new SelectionKey(target.bookingId(), target.selectionVersion());
        if (heldSelections.contains(selection)) {
            return HoldResult.CONFLICT;
        }
        if (target.quantity().value() > balance.available().value()) {
            return HoldResult.INSUFFICIENT;
        }

        balance = balance.holdAll(target.quantity());
        holdsById.put(holdId, requestedHold);
        heldSelections.add(selection);
        return new HoldResult(Status.HELD, requestedHold.holdId(), requestedHold.target());
    }

    public HoldTransitionResult confirmSale(String holdId, HoldTarget target) {
        return completeHold(holdId, target, Completion.SALE);
    }

    public HoldTransitionResult release(String holdId, HoldTarget target) {
        return completeHold(holdId, target, Completion.RELEASE);
    }

    public HoldTransitionResult restoreSale(String holdId, HoldTarget target, String returnId) {
        Hold.requireHoldId(holdId);
        Objects.requireNonNull(target, "선점 대상은 필수입니다");
        Hold.requireReturnId(returnId);
        if (!screeningId.equals(target.screeningId())) {
            return HoldTransitionResult.CONFLICT;
        }

        Hold hold = holdsById.get(holdId);
        if (hold == null) {
            return HoldTransitionResult.NOT_FOUND;
        }
        if (!hold.matches(target)) {
            return HoldTransitionResult.CONFLICT;
        }

        String registeredHoldId = holdIdsByReturnId.get(returnId);
        if (registeredHoldId != null && !registeredHoldId.equals(holdId)) {
            return HoldTransitionResult.CONFLICT;
        }
        if (hold.status() != Hold.Status.SOLD) {
            return hold.restoreSale(returnId);
        }

        StockBalance nextBalance = balance.restoreSale(hold.target().quantity());
        HoldTransitionResult result = hold.restoreSale(returnId);
        holdIdsByReturnId.put(returnId, holdId);
        balance = nextBalance;
        return result;
    }

    private HoldTransitionResult completeHold(String holdId, HoldTarget target, Completion completion) {
        Hold.requireHoldId(holdId);
        Objects.requireNonNull(target, "선점 대상은 필수입니다");
        if (!screeningId.equals(target.screeningId())) {
            return HoldTransitionResult.CONFLICT;
        }

        Hold hold = holdsById.get(holdId);
        if (hold == null) {
            return HoldTransitionResult.NOT_FOUND;
        }
        if (!hold.matches(target)) {
            return HoldTransitionResult.CONFLICT;
        }

        if (hold.status() != Hold.Status.HELD) {
            return completion == Completion.SALE ? hold.confirmSale() : hold.release();
        }

        TicketQuantity quantity = hold.target().quantity();
        StockBalance nextBalance = completion == Completion.SALE
                ? balance.confirmSale(quantity)
                : balance.release(quantity);
        HoldTransitionResult result = completion == Completion.SALE ? hold.confirmSale() : hold.release();
        balance = nextBalance;
        return result;
    }

    private enum Completion {
        SALE, RELEASE
    }

    private record SelectionKey(String bookingId, long selectionVersion) {
    }
}
