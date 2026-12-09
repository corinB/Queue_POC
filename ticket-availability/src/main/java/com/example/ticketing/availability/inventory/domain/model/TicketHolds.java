package com.example.ticketing.availability.inventory.domain.model;

import com.example.ticketing.availability.inventory.domain.vo.HoldBalance;
import com.example.ticketing.availability.inventory.domain.vo.HoldResult;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;

import java.util.Objects;

public final class TicketHolds {
    private final String screeningId;
    private HoldBalance balance;

    private TicketHolds(String screeningId, HoldBalance balance) {
        Objects.requireNonNull(screeningId, "회차 ID는 필수입니다");
        if (screeningId.isBlank()) {
            throw new IllegalArgumentException("회차 ID는 비어 있거나 공백일 수 없습니다");
        }
        this.screeningId = screeningId;
        this.balance = Objects.requireNonNull(balance, "가예약 재고는 필수입니다");
    }

    public static TicketHolds open(String screeningId, TicketQuantity total) {
        return new TicketHolds(screeningId, HoldBalance.initial(total));
    }

    public static TicketHolds restore(String screeningId, HoldBalance balance) {
        return new TicketHolds(screeningId, balance);
    }

    public String screeningId() {
        return screeningId;
    }

    public HoldBalance balance() {
        return balance;
    }

    public HoldResult holdAll(String holdId, HoldTarget target) {
        Hold hold = new Hold(holdId, target);
        if (!screeningId.equals(target.screeningId())) {
            return HoldResult.CONFLICT;
        }
        if (target.quantity().value() > balance.available().value()) {
            return HoldResult.INSUFFICIENT;
        }

        balance = balance.holdAll(target.quantity());
        return new HoldResult(HoldResult.Status.HELD, hold);
    }

    public HoldTransitionResult release(Hold hold) {
        return releaseWhen(hold, Hold.Status.HELD);
    }

    public HoldTransitionResult rejectPayment(Hold hold) {
        return releaseWhen(hold, Hold.Status.PROTECTED);
    }

    public HoldTransitionResult consume(Hold hold, SaleTarget confirmedSale) {
        Objects.requireNonNull(hold, "가예약 건은 필수입니다");
        Objects.requireNonNull(confirmedSale, "판매 확인 대상은 필수입니다");

        HoldTarget target = hold.target();
        if (!canSettle(hold, Hold.Status.PROTECTED)
                || !hold.holdId().equals(confirmedSale.holdId())
                || !target.screeningId().equals(confirmedSale.screeningId())
                || !target.reservationId().equals(confirmedSale.reservationId())
                || !target.quantity().equals(confirmedSale.quantity())) {
            return HoldTransitionResult.CONFLICT;
        }

        balance = balance.consume(target.quantity());
        hold.markConsumed();
        return HoldTransitionResult.CONSUMED;
    }

    public HoldTransitionResult reflectRestoration(SaleTarget restoredSale) {
        Objects.requireNonNull(restoredSale, "복구 확인 대상은 필수입니다");
        int restorable = balance.total().value() - balance.available().value() - balance.held().value();
        if (!screeningId.equals(restoredSale.screeningId()) || restoredSale.quantity().value() > restorable) {
            return HoldTransitionResult.CONFLICT;
        }

        balance = balance.reflectRestoration(restoredSale.quantity());
        return HoldTransitionResult.RESTORED;
    }

    private HoldTransitionResult releaseWhen(Hold hold, Hold.Status requiredStatus) {
        Objects.requireNonNull(hold, "가예약 건은 필수입니다");
        if (!canSettle(hold, requiredStatus)) {
            return HoldTransitionResult.CONFLICT;
        }

        balance = balance.release(hold.target().quantity());
        hold.markReleased();
        return HoldTransitionResult.RELEASED;
    }

    private boolean canSettle(Hold hold, Hold.Status requiredStatus) {
        return screeningId.equals(hold.target().screeningId())
                && hold.status() == requiredStatus
                && hold.target().quantity().value() <= balance.held().value();
    }
}
