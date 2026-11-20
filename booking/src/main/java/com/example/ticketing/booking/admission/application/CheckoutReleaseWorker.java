package com.example.ticketing.booking.admission.application;

import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Hint;
import com.example.ticketing.booking.admission.application.CheckoutReleaseStore.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

@Component
public class CheckoutReleaseWorker {
    private static final Logger LOG = LoggerFactory.getLogger(CheckoutReleaseWorker.class);
    private static final int PAGE_SIZE = 32;

    private final CheckoutReleaseStore store;
    private final Clock clock;
    private long offset;

    public CheckoutReleaseWorker(CheckoutReleaseStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Result apply(String entryId, Hint hint) {
        Result result = store.apply(entryId, hint, clock.instant());
        if (result == Result.CONFLICT) {
            LOG.warn("정원 반환 근거가 원래 신청과 일치하지 않습니다. entryId={}", entryId);
        }
        return result;
    }

    @Scheduled(fixedDelayString = "${booking.checkout-release.poll-delay-ms:1000}")
    public void poll() {
        try {
            var entries = store.pending(offset, PAGE_SIZE);
            int remaining = 0;
            for (String entryId : entries) {
                Result result = apply(entryId, null);
                if (result != Result.RELEASED && result != Result.ALREADY_RELEASED) {
                    remaining++;
                }
            }
            offset = entries.size() < PAGE_SIZE ? 0 : offset + remaining;
        } catch (DataAccessException failure) {
            LOG.warn("Redis 정원 반환 목록 처리가 지연됐습니다", failure);
        }
    }
}
