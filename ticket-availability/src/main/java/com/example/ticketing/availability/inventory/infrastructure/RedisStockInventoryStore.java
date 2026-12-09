package com.example.ticketing.availability.inventory.infrastructure;

import com.example.ticketing.availability.inventory.domain.model.Hold;
import com.example.ticketing.availability.inventory.domain.vo.HoldBalance;
import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Repository
public class RedisStockInventoryStore {
    private static final RedisScript<List> READ =
            RedisScript.of(new ClassPathResource("redis/inventory/read.lua"), List.class);
    private static final RedisScript<Long> COMMIT =
            RedisScript.of(new ClassPathResource("redis/inventory/commit.lua"), Long.class);

    private final StringRedisTemplate redis;

    public RedisStockInventoryStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Snapshot read(String screeningId, String holdId) {
        return read(screeningId, holdId, "");
    }

    public Snapshot read(String screeningId, String holdId, String attemptId) {
        List<?> values = redis.execute(READ, keys(screeningId, holdId), attemptId);
        if (values == null || values.isEmpty()) {
            throw new IllegalStateException("회차 가예약 재고가 초기화되지 않았습니다.");
        }
        var balance = new HoldBalance(quantity(values, 0), quantity(values, 1), quantity(values, 2));
        StoredHold hold = null;
        if (!value(values, 8).isEmpty()) {
            var target = new HoldTarget(value(values, 4), value(values, 5), Long.parseLong(value(values, 6)),
                    quantity(values, 7));
            var status = StoredStatus.valueOf(value(values, 8));
            var micros = value(values, 9);
            var heldAt = micros.isEmpty() ? null : Instant.EPOCH.plus(Long.parseLong(micros), ChronoUnit.MICROS);
            hold = new StoredHold(target, status, heldAt, "1".equals(value(values, 10)),
                    value(values, 12), "1".equals(value(values, 13)));
        }
        return new Snapshot(balance, value(values, 3), value(values, 11), hold);
    }

    public boolean commit(String screeningId, String holdId, Snapshot expected, HoldBalance balance,
                          HoldTarget target, StoredStatus status, boolean restored, Instant deadline) {
        return write(screeningId, holdId, expected, balance, target, status, restored, deadline, "", "");
    }

    public boolean commitProtection(String screeningId, String holdId, Snapshot expected, HoldTarget target,
                                    StoredStatus status, String attemptId, boolean protect) {
        return write(screeningId, holdId, expected, expected.balance(), target, status, expected.hold().restored(),
                null, attemptId, protect ? "protect" : "unprotect");
    }

    private boolean write(String screeningId, String holdId, Snapshot expected, HoldBalance balance,
                          HoldTarget target, StoredStatus status, boolean restored, Instant deadline,
                          String attemptId, String protectionAction) {
        String deadlineMicros = deadline == null ? "" : Long.toString(Instant.EPOCH.until(deadline, ChronoUnit.MICROS));
        Long result = redis.execute(COMMIT, keys(screeningId, holdId),
                expected.stockVersion(), expected.holdVersion(),
                Integer.toString(balance.available().value()), Integer.toString(balance.held().value()),
                target.screeningId(), target.reservationId(), Long.toString(target.selectionVersion()),
                Integer.toString(target.quantity().value()), status.name(), restored ? "1" : "0", deadlineMicros,
                attemptId, protectionAction);
        return Long.valueOf(1).equals(result);
    }

    private static TicketQuantity quantity(List<?> values, int index) {
        return new TicketQuantity(Integer.parseInt(value(values, index)));
    }

    private static String value(List<?> values, int index) {
        return (String) values.get(index);
    }

    private static List<String> keys(String screeningId, String holdId) {
        return List.of("ticket:screening:" + screeningId + ":stock", "ticket:hold:" + holdId);
    }

    public enum StoredStatus {
        HELD(Hold.Status.HELD), PROTECTED(Hold.Status.PROTECTED), RELEASED(Hold.Status.RELEASED),
        CONSUMED(Hold.Status.CONSUMED), INSUFFICIENT(null), EXPIRED(null);

        private final Hold.Status domainStatus;

        StoredStatus(Hold.Status domainStatus) {
            this.domainStatus = domainStatus;
        }

        public Hold.Status domainStatus() {
            return domainStatus;
        }
    }

    public record StoredHold(HoldTarget target, StoredStatus status, Instant heldAt, boolean restored,
                             String protectingAttempt, boolean protectionReleased) {}

    public record Snapshot(HoldBalance balance, String stockVersion, String holdVersion, StoredHold hold) {}
}
