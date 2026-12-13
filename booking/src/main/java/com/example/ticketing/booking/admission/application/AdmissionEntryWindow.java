package com.example.ticketing.booking.admission.application;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class AdmissionEntryWindow<C, R> {
    private static final long COLLECTION_NANOS = Duration.ofMillis(5).toNanos();
    private static final int SCREENING_LIMIT = 10;
    private static final int JVM_LIMIT = 64;

    private final LongSupplier nanoTime;
    private final Scheduler timer;
    private final Object lock = new Object();
    private final Map<String, Window> windows = new HashMap<>();
    private int pending;

    public AdmissionEntryWindow() {
        this(System::nanoTime, Schedulers.parallel());
    }

    AdmissionEntryWindow(LongSupplier nanoTime, Scheduler timer) {
        this.nanoTime = nanoTime;
        this.timer = timer;
    }

    public Mono<R> submit(String screeningId, C candidate, Function<List<C>, Mono<List<R>>> batch,
                          Supplier<Mono<R>> single) {
        return Mono.defer(() -> {
            Window window;
            int index;
            synchronized (lock) {
                long now = nanoTime.getAsLong();
                var current = windows.get(screeningId);
                if (pending >= JVM_LIMIT || (current != null && !current.acceptsCandidates(now))) {
                    window = null;
                    index = -1;
                } else {
                    window = current == null ? new Window(screeningId, now + COLLECTION_NANOS, batch) : current;
                    if (current == null) {
                        windows.put(screeningId, window);
                    }
                    index = window.candidates.size();
                    window.candidates.add(candidate);
                    pending++;
                }
            }

            if (window == null) {
                return single.get();
            }
            if (index == SCREENING_LIMIT - 1) {
                window.full.tryEmitEmpty();
            }
            return window.results.map(results -> results.get(index));
        });
    }

    private Mono<List<R>> dispatch(Window window, Function<List<C>, Mono<List<R>>> batch) {
        synchronized (lock) {
            window.dispatching = true;
        }
        var candidates = List.copyOf(window.candidates);
        return batch.apply(candidates).map(results -> {
            if (results.size() != candidates.size()) {
                throw new IllegalStateException("Unexpected entry batch response size");
            }
            return List.copyOf(results);
        }).switchIfEmpty(Mono.error(() -> new IllegalStateException("Missing entry batch response")));
    }

    private void release(String screeningId, Window window) {
        synchronized (lock) {
            if (windows.remove(screeningId, window)) {
                pending -= window.candidates.size();
            }
        }
    }

    private final class Window {
        private final long deadline;
        private final List<C> candidates = new ArrayList<>(SCREENING_LIMIT);
        private final Sinks.One<Void> full = Sinks.one();
        private final Mono<List<R>> results;
        private boolean dispatching;

        private Window(String screeningId, long deadline, Function<List<C>, Mono<List<R>>> batch) {
            this.deadline = deadline;
            Mono<Void> timeout = Mono.defer(() ->
                    Mono.delay(Duration.ofNanos(Math.max(0, deadline - nanoTime.getAsLong())), timer).then());
            results = Mono.firstWithSignal(full.asMono(), timeout)
                    .then(Mono.defer(() -> dispatch(this, batch)))
                    .doOnSuccess(ignored -> release(screeningId, this))
                    .doOnError(ignored -> release(screeningId, this))
                    .cache(); // Redis completion belongs to the window, even if a requester disconnects.
        }

        private boolean acceptsCandidates(long now) {
            return !dispatching && deadline - now > 0 && candidates.size() < SCREENING_LIMIT;
        }
    }
}
