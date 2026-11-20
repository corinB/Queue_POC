package com.example.ticketing.availability.reservation.infrastructure;

import com.example.ticketing.availability.reservation.application.CheckoutReleaseProjection;
import com.example.ticketing.availability.reservation.application.CheckoutReleaseWork;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

@Repository
@ConditionalOnProperty(name = "ticketing.admission.mode", havingValue = "split")
class RedisCheckoutReleaseProjection implements CheckoutReleaseProjection {
    private static final String WORK_PREFIX = "booking:checkout-release:work:";
    private static final String PENDING = "booking:checkout-release:pending";
    private static final DefaultRedisScript<Long> REGISTER = new DefaultRedisScript<>();

    static {
        REGISTER.setLocation(new ClassPathResource("redis/admission/register-checkout-release.lua"));
        REGISTER.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    RedisCheckoutReleaseProjection(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public boolean register(CheckoutReleaseWork work) {
        Long result = redis.execute(REGISTER, List.of(WORK_PREFIX + work.entryId(), PENDING),
                json.writeValueAsString(CheckoutReleaseReady.from(work)), Long.toString(work.occurredAt().toEpochMilli()), work.entryId());
        if (result == null) {
            throw new DataRetrievalFailureException("정원 반환 작업 등록 결과를 확인할 수 없습니다");
        }
        return result == 1L;
    }
}
