package com.example.ticketing.booking.admission.application;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@Timeout(10)
class AdmissionEntryWindowTest {
    private static final Duration COLLECTION = Duration.ofMillis(5);
    private final VirtualTimeScheduler timer = VirtualTimeScheduler.create();
    private final AdmissionEntryWindow<Integer, String> window =
            new AdmissionEntryWindow<>(() -> timer.now(TimeUnit.NANOSECONDS), timer);

    @Test
    @DisplayName("첫 후보부터 5ms 후 한 번만 배치를 시작한다")
    void dispatchesAfterFiveMillis() {
        var batches = new AtomicInteger();
        StepVerifier.create(window.submit("screening", 1, candidates -> {
                    batches.incrementAndGet();
                    return Mono.just(List.of("batch"));
                }, () -> Mono.just("single")))
                .then(() -> timer.advanceTimeBy(Duration.ofMillis(4)))
                .then(() -> assertEquals(0, batches.get()))
                .then(() -> timer.advanceTimeBy(Duration.ofMillis(1)))
                .expectNext("batch")
                .verifyComplete();
        assertEquals(1, batches.get());
    }

    @Test
    @DisplayName("열 번째 후보에서 즉시 확정하고 요청별 결과를 순서대로 전달한다")
    void dispatchesAtTenAndPublishesByIndex() {
        var batches = new AtomicInteger();
        Function<List<Integer>, Mono<List<String>>> batch = candidates -> {
            batches.incrementAndGet();
            return Mono.just(candidates.stream().map(candidate -> "batch-" + candidate).toList());
        };
        var requests = new ArrayList<CompletableFuture<String>>();
        for (int candidate = 0; candidate < 9; candidate++) {
            requests.add(window.submit("screening", candidate, batch, () -> Mono.just("single")).toFuture());
        }
        assertEquals(0, batches.get());
        requests.add(window.submit("screening", 9, batch, () -> Mono.just("single")).toFuture());
        assertEquals(1, batches.get());
        for (int candidate = 0; candidate < 10; candidate++) {
            assertEquals("batch-" + candidate, requests.get(candidate).join());
        }
        timer.advanceTimeBy(COLLECTION);
        assertEquals(1, batches.get());
    }

    @Test
    @DisplayName("마감 정각에 도착한 후보는 예약된 배치를 기다리지 않고 단건으로 처리한다")
    void excludesCandidateAtDeadline() {
        var time = new AtomicLong();
        var delayedWindow = new AdmissionEntryWindow<Integer, String>(time::get, timer);
        var first = delayedWindow.submit("screening", 1, candidates -> {
            assertEquals(List.of(1), candidates);
            return Mono.just(List.of("batch"));
        }, () -> Mono.just("single")).toFuture();

        time.set(COLLECTION.toNanos());
        assertEquals("single", delayedWindow.submit("screening", 2,
                candidates -> Mono.just(List.of("unexpected")), () -> Mono.just("single")).block());
        assertFalse(first.isDone());
        timer.advanceTimeBy(COLLECTION);
        assertEquals("batch", first.join());
    }

    @Test
    @DisplayName("Redis 완료 전까지 JVM 후보 64명을 세고 진행 중인 회차는 단건으로 처리한다")
    void fallsBackAtJvmCapacityAndWhenScreeningDispatches() {
        var slot = Sinks.<List<String>>one();
        var requests = new ArrayList<CompletableFuture<String>>();
        for (int screening = 0; screening < 64; screening++) {
            requests.add(window.submit("screening-" + screening, 1, candidates -> slot.asMono(),
                    () -> Mono.just("single")).toFuture());
        }

        timer.advanceTimeBy(COLLECTION);
        for (String screening : List.of("screening-0", "screening-64")) {
            assertEquals("single", window.submit(screening, 2, candidates -> Mono.just(List.of("unexpected")),
                    () -> Mono.just("single")).block());
        }

        slot.tryEmitValue(List.of("batch"));
        for (var request : requests) {
            assertEquals("batch", request.join());
        }
        var next = window.submit("screening-64", 2, candidates -> Mono.just(List.of("batch")),
                () -> Mono.just("single")).toFuture();
        timer.advanceTimeBy(COLLECTION);
        assertEquals("batch", next.join());
    }

    @Test
    @DisplayName("첫 요청이 연결을 끊어도 배치를 제출하고 후보별 순서와 Redis 완료를 유지한다")
    void cancellationDoesNotCancelSharedDispatch() {
        var redis = Sinks.<List<String>>one();
        var cancelled = new AtomicInteger();
        var batches = new AtomicInteger();
        Function<List<Integer>, Mono<List<String>>> batch = candidates -> {
            assertEquals(List.of(1, 2, 3), candidates);
            batches.incrementAndGet();
            return redis.asMono().doOnCancel(cancelled::incrementAndGet);
        };
        var leader = window.submit("screening", 1, batch, () -> Mono.just("single")).toFuture();
        var follower = window.submit("screening", 2, batch, () -> Mono.just("single")).toFuture();
        leader.cancel(true);

        StepVerifier.create(window.submit("screening", 3, batch, () -> Mono.just("single")))
                .then(() -> timer.advanceTimeBy(COLLECTION))
                .then(() -> follower.cancel(true))
                .then(() -> {
                    assertEquals(1, batches.get());
                    assertEquals(0, cancelled.get());
                    redis.tryEmitValue(List.of("first", "second", "third"));
                })
                .expectNext("third")
                .verifyComplete();
    }

    @Test
    @DisplayName("모든 요청이 연결을 끊어도 Redis 배치가 끝날 때까지 회차 창을 유지한다")
    void cancelledWindowStaysOpenUntilRedisCompletes() {
        var redis = Sinks.<List<String>>one();
        var batches = new AtomicInteger();
        var request = window.submit("screening", 1, candidates -> {
            batches.incrementAndGet();
            return redis.asMono();
        }, () -> Mono.just("single")).toFuture();
        request.cancel(true);

        timer.advanceTimeBy(COLLECTION);
        assertEquals(1, batches.get());
        assertEquals("single", window.submit("screening", 2, candidates -> Mono.just(List.of("unexpected")),
                () -> Mono.just("single")).block());
        assertEquals(Sinks.EmitResult.OK, redis.tryEmitValue(List.of("batch")));

        StepVerifier.create(window.submit("screening", 3, candidates -> Mono.just(List.of("new batch")),
                        () -> Mono.just("single")))
                .then(() -> timer.advanceTimeBy(COLLECTION))
                .expectNext("new batch")
                .verifyComplete();
    }

    @Test
    @DisplayName("Redis 배치 실패를 그대로 전달하고 다음 창을 열 수 있다")
    void propagatesSharedBatchFailureWithoutSingleRetry() {
        var failure = new IllegalStateException("batch response lost");
        var redis = Sinks.<List<String>>one();
        var first = window.submit("screening", 1, candidates -> redis.asMono(), () -> Mono.just("single")).toFuture();
        StepVerifier.create(window.submit("screening", 2, candidates -> redis.asMono(), () -> Mono.just("single")))
                .then(() -> timer.advanceTimeBy(COLLECTION))
                .then(() -> redis.tryEmitError(failure))
                .expectErrorMatches(error -> error == failure)
                .verify();
        StepVerifier.create(Mono.fromFuture(first)).expectErrorMatches(error -> error == failure).verify();

        StepVerifier.create(window.submit("screening", 3, candidates -> Mono.just(List.of("next")),
                        () -> Mono.just("single")))
                .then(() -> timer.advanceTimeBy(COLLECTION))
                .expectNext("next")
                .verifyComplete();
    }
}
