package com.example.ticketing.availability.schedule.infrastructure;

import java.util.List;

import com.example.ticketing.availability.schedule.application.ScreeningRuntime;
import com.example.ticketing.availability.schedule.domain.model.Screening;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisScreeningRuntime implements ScreeningRuntime {
    private static final DefaultRedisScript<Long> INITIALIZE =
            new DefaultRedisScript<>();
    private static final DefaultRedisScript<Long> READY = new DefaultRedisScript<>(
            "return redis.call('EXISTS', KEYS[1], KEYS[2])", Long.class);

    static {
        INITIALIZE.setLocation(new ClassPathResource("redis/schedule/initialize.lua"));
        INITIALIZE.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;

    public RedisScreeningRuntime(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void initialize(Screening screening, int capacity, int waitingLimit) {
        Long result = redis.execute(INITIALIZE, keys(screening.id().value()),
                String.valueOf(screening.totalAllocation().value()), String.valueOf(capacity),
                String.valueOf(waitingLimit), String.valueOf(screening.times().opensAt().toEpochMilli()),
                String.valueOf(screening.times().closesAt().toEpochMilli()));
        if (!Long.valueOf(1).equals(result)) {
            throw new DataRetrievalFailureException("Screening runtime is incomplete");
        }
    }

    @Override
    public boolean ready(String screeningId) {
        return Long.valueOf(2).equals(redis.execute(READY, keys(screeningId)));
    }

    @Override
    public int payingCount(String screeningId) {
        Object value = redis.opsForHash().get(keys(screeningId).get(1), "checkoutCount");
        return value == null ? 0 : Integer.parseInt(value.toString());
    }

    private static List<String> keys(String screeningId) {
        String prefix = "ticket:screening:" + screeningId;
        return List.of(prefix + ":stock", prefix + ":admission");
    }
}
