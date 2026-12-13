package com.example.ticketing.availability.schedule.infrastructure;

import java.util.List;

import com.example.ticketing.availability.schedule.application.ScreeningRuntime;
import com.example.ticketing.availability.schedule.domain.model.Screening;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisScreeningRuntime implements ScreeningRuntime {
    private static final DefaultRedisScript<Long> INITIALIZE =
            new DefaultRedisScript<>();
    private static final DefaultRedisScript<Long> INITIALIZE_STOCK = new DefaultRedisScript<>();
    private static final DefaultRedisScript<Long> READY = new DefaultRedisScript<>(
            "return redis.call('EXISTS', KEYS[1], KEYS[2])", Long.class);
    private static final DefaultRedisScript<Long> STOCK_READY = new DefaultRedisScript<>("""
            local stock = redis.call('HMGET', KEYS[1], 'total', 'available', 'held')
            if stock[1] and stock[2] and stock[3] then return 1 end
            return 0
            """, Long.class);

    static {
        INITIALIZE.setLocation(new ClassPathResource("redis/schedule/initialize.lua"));
        INITIALIZE.setResultType(Long.class);
        INITIALIZE_STOCK.setLocation(new ClassPathResource("redis/schedule/initialize-stock.lua"));
        INITIALIZE_STOCK.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final boolean split;

    public RedisScreeningRuntime(StringRedisTemplate redis,
                                 @Value("${ticketing.admission.mode:legacy}") String admissionMode) {
        this.redis = redis;
        this.split = "split".equals(admissionMode);
    }

    @Override
    public void initialize(Screening screening, int capacity, int waitingLimit) {
        List<String> keys = keys(screening.id().value());
        String total = String.valueOf(screening.totalAllocation().value());
        Long result = split ? redis.execute(INITIALIZE_STOCK, List.of(keys.getFirst()), total)
                : redis.execute(INITIALIZE, keys, total, String.valueOf(capacity),
                String.valueOf(waitingLimit), String.valueOf(screening.times().opensAt().toEpochMilli()),
                String.valueOf(screening.times().closesAt().toEpochMilli()));
        if (!Long.valueOf(1).equals(result)) {
            throw new DataRetrievalFailureException("Screening runtime is incomplete");
        }
    }

    @Override
    public void publishBookingReadiness(String screeningId, int totalQuantity) {
        redis.opsForValue().set(prefix(screeningId) + ":booking-ready", String.valueOf(totalQuantity));
    }

    @Override
    public boolean ready(String screeningId) {
        List<String> keys = keys(screeningId);
        return split ? Long.valueOf(1).equals(redis.execute(STOCK_READY, List.of(keys.getFirst())))
                : Long.valueOf(2).equals(redis.execute(READY, keys));
    }

    @Override
    public int payingCount(String screeningId) {
        if (split) {
            return 0;
        }
        Object value = redis.opsForHash().get(keys(screeningId).get(1), "checkoutCount");
        return value == null ? 0 : Integer.parseInt(value.toString());
    }

    private static List<String> keys(String screeningId) {
        String prefix = prefix(screeningId);
        return List.of(prefix + ":stock", prefix + ":admission");
    }

    private static String prefix(String screeningId) {
        return "ticket:screening:" + screeningId;
    }
}
