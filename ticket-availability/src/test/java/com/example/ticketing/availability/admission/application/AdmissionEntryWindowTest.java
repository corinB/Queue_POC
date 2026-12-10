package com.example.ticketing.availability.admission.application;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class AdmissionEntryWindowTest {

    private static final long WINDOW_NANOS = 5_000_000;

    @Test
    @DisplayName("후보 열 명이 차면 5ms 전에도 즉시 확정하고 각 요청에 해당 결과를 전달한다")
    void dispatchesAtTenAndPublishesByIndex() throws Exception {
        var clock = new AtomicLong();
        var window = new AdmissionEntryWindow<Integer, String>(clock::get);
        var batchSize = new AtomicLong();
        Function<List<Integer>, List<String>> batch = candidates -> {
            batchSize.set(candidates.size());
            return candidates.stream().map(candidate -> "batch-" + candidate).toList();
        };
        var requests = new ArrayList<Future<String>>();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int candidate = 0; candidate < 10; candidate++) {
                int id = candidate;
                requests.add(executor.submit(() -> window.submit("screening", id, batch, () -> "single")));
            }

            for (int id = 0; id < 10; id++) {
                assertEquals("batch-" + id, requests.get(id).get());
            }
            assertEquals(10, batchSize.get());
        } finally {
            shutdown(executor, clock);
        }
    }

    @Test
    @DisplayName("5ms에 도달한 후보는 단건으로 처리하고 기존 창의 후보만 확정한다")
    void excludesCandidateAtDeadline() throws Exception {
        var clock = new AtomicLong();
        var lateRequest = new ThreadLocal<Boolean>();
        var leaderCheckingTime = new CountDownLatch(2);
        var window = new AdmissionEntryWindow<Integer, String>(() -> {
            if (Boolean.TRUE.equals(lateRequest.get())) {
                return WINDOW_NANOS;
            }
            leaderCheckingTime.countDown();
            return clock.get();
        });
        Function<List<Integer>, List<String>> batch = candidates -> {
            assertEquals(WINDOW_NANOS, clock.get());
            assertEquals(List.of(1), candidates);
            return List.of("batch-1");
        };
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var first = executor.submit(() -> window.submit("screening", 1, batch, () -> "single-1"));
            assertTrue(leaderCheckingTime.await(3, TimeUnit.SECONDS));
            var late = executor.submit(() -> {
                lateRequest.set(true);
                return window.submit("screening", 2, batch, () -> "single-2");
            });

            assertEquals("single-2", late.get(3, TimeUnit.SECONDS));
            clock.set(WINDOW_NANOS);
            assertEquals("batch-1", first.get(3, TimeUnit.SECONDS));
        } finally {
            shutdown(executor, clock);
        }
    }

    @Test
    @DisplayName("JVM 한도인 64개와 확정 중인 회차에서는 즉시 단건으로 처리한다")
    void fallsBackAtJvmCapacityAndWhenScreeningDispatches() throws Exception {
        var clock = new AtomicLong();
        var window = new AdmissionEntryWindow<Integer, String>(() -> clock.getAndAdd(WINDOW_NANOS));
        var batchesStarted = new CountDownLatch(64);
        var firstBatchStarted = new CountDownLatch(1);
        var mayFinish = new CountDownLatch(1);
        var requests = new ArrayList<Future<String>>();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int screening = 0; screening < 64; screening++) {
                String screeningId = "screening-" + screening;
                requests.add(executor.submit(() -> window.submit(screeningId, 1, candidates -> {
                    firstBatchStarted.countDown();
                    batchesStarted.countDown();
                    await(mayFinish);
                    return List.of("batch");
                }, () -> "single")));
                if (screening == 0) {
                    assertTrue(firstBatchStarted.await(3, TimeUnit.SECONDS));
                    assertEquals("single", window.submit(screeningId, 2, candidates -> List.of("unexpected"), () -> "single"));
                }
            }
            assertTrue(batchesStarted.await(3, TimeUnit.SECONDS));

            assertEquals("single", window.submit("screening-64", 2, candidates -> List.of("unexpected"), () -> "single"));

            mayFinish.countDown();
            for (var request : requests) {
                assertEquals("batch", request.get());
            }

            assertEquals("batch", window.submit("screening-64", 2, candidates -> List.of("batch"), () -> "single"));
        } finally {
            mayFinish.countDown();
            shutdown(executor, clock);
        }
    }

    @Test
    @DisplayName("배치 확정 응답이 유실되면 모든 후보가 같은 실패를 받고 이후 창을 다시 열 수 있다")
    void propagatesSharedBatchFailureWithoutSingleRetry() throws Exception {
        var clock = new AtomicLong();
        var advanceClock = new AtomicBoolean();
        var window = new AdmissionEntryWindow<Integer, String>(() ->
                advanceClock.get() ? clock.getAndAdd(WINDOW_NANOS) : clock.get());
        var failure = new IllegalStateException("batch response lost");
        var requests = new ArrayList<Future<String>>();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (int candidate = 0; candidate < 10; candidate++) {
                int id = candidate;
                requests.add(executor.submit(() -> window.submit("screening", id, candidates -> {
                    throw failure;
                }, () -> "single")));
            }
            for (var request : requests) {
                assertSame(failure, assertThrows(ExecutionException.class, request::get).getCause());
            }
            advanceClock.set(true);
            assertEquals("replacement", window.submit("screening", 10,
                    candidates -> List.of("replacement"), () -> "single"));
        } finally {
            shutdown(executor, clock);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void shutdown(ExecutorService executor, AtomicLong clock) {
        executor.shutdownNow();
        clock.addAndGet(WINDOW_NANOS);
    }
}
