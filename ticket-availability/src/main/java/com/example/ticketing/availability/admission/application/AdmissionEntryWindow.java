package com.example.ticketing.availability.admission.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class AdmissionEntryWindow<C, R> {

    private static final long COLLECTION_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final int SCREENING_LIMIT = 10;
    private static final int JVM_LIMIT = 64;

    private final LongSupplier nanoTime;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Window<C, R>> windows = new HashMap<>();
    private int pending;

    public AdmissionEntryWindow() {
        this(System::nanoTime);
    }

    AdmissionEntryWindow(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    public R submit(String screeningId, C candidate, Function<List<C>, List<R>> batch, Supplier<R> single) {
        var enrollment = collect(screeningId, candidate);
        if (enrollment == null) {
            return single.get();
        }
        if (enrollment.leader()) {
            dispatch(screeningId, enrollment.window(), batch);
        }
        try {
            return enrollment.entry().result().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) failure.getCause();
        }
    }

    private Enrollment<C, R> collect(String screeningId, C candidate) {
        lock.lock();
        try {
            if (pending >= JVM_LIMIT) {
                return null;
            }

            long now = nanoTime.getAsLong();
            var window = windows.get(screeningId);
            boolean leader = window == null;
            if (leader) {
                window = new Window<>(now + COLLECTION_NANOS, lock.newCondition());
                windows.put(screeningId, window);
            } else if (window.dispatching || window.deadline - now <= 0 || window.entries.size() == SCREENING_LIMIT) {
                return null;
            }

            var entry = new Entry<C, R>(candidate, new CompletableFuture<>());
            window.entries.add(entry);
            pending++;
            if (window.entries.size() == SCREENING_LIMIT) {
                window.full.signal();
            }
            return new Enrollment<>(window, entry, leader);
        } finally {
            lock.unlock();
        }
    }

    private void dispatch(String screeningId, Window<C, R> window, Function<List<C>, List<R>> batch) {
        boolean interrupted = false;
        try {
            lock.lock();
            try {
                while (window.entries.size() < SCREENING_LIMIT) {
                    long remaining = window.deadline - nanoTime.getAsLong();
                    if (remaining <= 0) {
                        break;
                    }
                    try {
                        window.full.awaitNanos(remaining);
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
                window.dispatching = true;
            } finally {
                lock.unlock();
            }

            // The window is closed, so enrollment order remains stable for response mapping.
            var candidates = window.entries.stream().map(Entry::candidate).toList();
            var results = List.copyOf(batch.apply(candidates));
            if (results.size() != candidates.size()) {
                throw new IllegalStateException("Unexpected entry batch response size");
            }
            release(screeningId, window);
            for (int index = 0; index < results.size(); index++) {
                window.entries.get(index).result().complete(results.get(index));
            }
        } catch (RuntimeException | Error failure) {
            release(screeningId, window);
            var completionFailure = new CompletionException(failure);
            window.entries.forEach(entry -> entry.result().completeExceptionally(completionFailure));
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void release(String screeningId, Window<C, R> window) {
        lock.lock();
        try {
            if (windows.remove(screeningId, window)) {
                pending -= window.entries.size();
            }
        } finally {
            lock.unlock();
        }
    }

    private static final class Window<C, R> {

        private final long deadline;
        private final Condition full;
        private final List<Entry<C, R>> entries = new ArrayList<>(SCREENING_LIMIT);
        private boolean dispatching;

        private Window(long deadline, Condition full) {
            this.deadline = deadline;
            this.full = full;
        }
    }

    private record Entry<C, R>(C candidate, CompletableFuture<R> result) {
    }

    private record Enrollment<C, R>(Window<C, R> window, Entry<C, R> entry, boolean leader) {
    }
}
