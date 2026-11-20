package com.example.ticketing.booking.admission.infrastructure;

import com.example.ticketing.booking.admission.application.CheckoutReleaseStore;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public class RedisCheckoutReleaseStore implements CheckoutReleaseStore {
    private static final String PENDING = "booking:checkout-release:pending";
    private static final String WORK = "booking:checkout-release:work:";
    private static final String APPLIED = "booking:checkout-release:applied:";
    private static final String PREPARATION_DUE = "booking:preparation:due";
    private static final DefaultRedisScript<String> APPLY = new DefaultRedisScript<>();

    static {
        APPLY.setLocation(new ClassPathResource("redis/admission/apply-checkout-release.lua"));
        APPLY.setResultType(String.class);
    }

    private final StringRedisTemplate redis;

    public RedisCheckoutReleaseStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public List<String> pending(long offset, int limit) {
        var entries = redis.opsForZSet().range(PENDING, offset, offset + limit - 1);
        return entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public Result apply(String entryId, Hint hint, Instant now) {
        var keys = List.of(WORK + entryId, PENDING, APPLIED + entryId, PREPARATION_DUE);
        String outcome = hint == null
                ? redis.execute(APPLY, keys, entryId, now.toString())
                : redis.execute(APPLY, keys, entryId, now.toString(), hint.screeningId(), hint.buyerId(),
                        hint.reservationId(), hint.orderId() == null ? "" : hint.orderId(), hint.outcome());
        if (outcome == null) {
            throw new DataRetrievalFailureException("Redis 정원 반환 결과를 확인할 수 없습니다");
        }
        return Result.valueOf(outcome);
    }
}
