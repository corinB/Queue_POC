package com.example.ticketing.availability.inventory.application;

import com.example.ticketing.availability.inventory.domain.model.Hold;
import com.example.ticketing.availability.inventory.domain.model.HoldTransitionResult;
import com.example.ticketing.availability.inventory.domain.model.TicketHolds;
import com.example.ticketing.availability.inventory.domain.vo.HoldBalance;
import com.example.ticketing.availability.inventory.domain.vo.HoldResult;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.infrastructure.RedisStockInventoryStore;
import com.example.ticketing.availability.inventory.infrastructure.RedisStockInventoryStore.StoredStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.function.BiFunction;

@Service
public class StockInventory {
    private final RedisStockInventoryStore store;

    public StockInventory(RedisStockInventoryStore store) {
        this.store = store;
    }

    public HoldBalance balance(String screeningId) {
        return store.read(screeningId, "").balance();
    }

    public HoldDecision hold(String holdId, HoldTarget target, Instant deadline) {
        while (true) {
            var current = store.read(target.screeningId(), holdId);
            var original = current.hold();
            if (original != null) {
                if (!original.target().equals(target)) {
                    throw new IllegalStateException("같은 가예약 ID에 다른 대상이 연결됐습니다.");
                }
                return switch (original.status()) {
                    case EXPIRED -> new HoldDecision(HoldOutcome.EXPIRED, null);
                    case INSUFFICIENT -> new HoldDecision(HoldOutcome.INSUFFICIENT, null);
                    default -> new HoldDecision(HoldOutcome.HELD, original.heldAt());
                };
            }
            var holds = TicketHolds.restore(target.screeningId(), current.balance());
            HoldResult result = holds.holdAll(holdId, target);
            StoredStatus status = switch (result.status()) {
                case HELD -> StoredStatus.HELD;
                case INSUFFICIENT -> StoredStatus.INSUFFICIENT;
                case CONFLICT -> throw new IllegalStateException("회차와 가예약 대상이 일치하지 않습니다.");
            };
            store.commit(target.screeningId(), holdId, current, holds.balance(), target, status, false, deadline);
        }
    }

    public boolean protect(String holdId, HoldTarget target, String attemptId) {
        return changeProtection(holdId, target, attemptId, true);
    }

    public boolean unprotect(String holdId, HoldTarget target, String attemptId) {
        return changeProtection(holdId, target, attemptId, false);
    }

    public boolean consume(String holdId, HoldTarget target) {
        var sale = new SaleTarget(holdId, target.screeningId(), target.reservationId(), target.quantity());
        return transition(holdId, target, StoredStatus.CONSUMED, (holds, hold) -> holds.consume(hold, sale));
    }

    public boolean release(String holdId, HoldTarget target) {
        return transition(holdId, target, StoredStatus.RELEASED, TicketHolds::release);
    }

    public boolean rejectPayment(String holdId, HoldTarget target) {
        return transition(holdId, target, StoredStatus.RELEASED, TicketHolds::rejectPayment);
    }

    public boolean reflectRestoration(SaleTarget sale) {
        while (true) {
            var current = store.read(sale.screeningId(), sale.holdId());
            var original = current.hold();
            if (original == null || original.status() != StoredStatus.CONSUMED
                    || !original.target().screeningId().equals(sale.screeningId())
                    || !original.target().reservationId().equals(sale.reservationId())
                    || !original.target().quantity().equals(sale.quantity())) {
                return false;
            }
            if (original.restored()) {
                return true;
            }
            var holds = TicketHolds.restore(sale.screeningId(), current.balance());
            if (holds.reflectRestoration(sale) == HoldTransitionResult.CONFLICT) {
                return false;
            }
            if (store.commit(sale.screeningId(), sale.holdId(), current, holds.balance(),
                    original.target(), original.status(), true, null)) {
                return true;
            }
        }
    }

    private boolean transition(String holdId, HoldTarget target, StoredStatus next,
                               BiFunction<TicketHolds, Hold, HoldTransitionResult> apply) {
        while (true) {
            var current = store.read(target.screeningId(), holdId);
            var original = current.hold();
            if (original == null || !original.target().equals(target) || original.status().domainStatus() == null) {
                return false;
            }
            if (original.status() == next) {
                return true;
            }
            var hold = Hold.restore(holdId, target, original.status().domainStatus());
            var holds = TicketHolds.restore(target.screeningId(), current.balance());
            if (apply.apply(holds, hold) == HoldTransitionResult.CONFLICT) {
                return false;
            }
            if (store.commit(target.screeningId(), holdId, current, holds.balance(), target,
                    StoredStatus.valueOf(hold.status().name()), original.restored(), null)) {
                return true;
            }
        }
    }

    private boolean changeProtection(String holdId, HoldTarget target, String attemptId, boolean protect) {
        if (attemptId == null || attemptId.isBlank()) {
            throw new IllegalArgumentException("승인 시도 ID가 필요합니다.");
        }
        while (true) {
            var current = store.read(target.screeningId(), holdId, attemptId);
            var original = current.hold();
            if (original == null || !original.target().equals(target) || original.status().domainStatus() == null) {
                return false;
            }
            if (original.protectionReleased()) {
                return !protect;
            }
            boolean sameAttempt = attemptId.equals(original.protectingAttempt());
            if (protect && original.status() == StoredStatus.PROTECTED) {
                return sameAttempt;
            }
            if (!protect && !sameAttempt) {
                return false;
            }
            var hold = Hold.restore(holdId, target, original.status().domainStatus());
            var result = protect ? hold.protect() : hold.unprotect();
            if (result == HoldTransitionResult.CONFLICT) {
                return false;
            }
            if (store.commitProtection(target.screeningId(), holdId, current, target,
                    StoredStatus.valueOf(hold.status().name()), attemptId, protect)) {
                return true;
            }
        }
    }

    public enum HoldOutcome { HELD, EXPIRED, INSUFFICIENT }
    public record HoldDecision(HoldOutcome outcome, Instant heldAt) {}
}
