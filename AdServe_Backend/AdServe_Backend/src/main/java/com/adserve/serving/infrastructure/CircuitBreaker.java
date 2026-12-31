package com.adserve.serving.infrastructure;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal lock-free circuit breaker for the Redis cache (LLD section 6.2).
 * CLOSED -(N consecutive failures)-> OPEN -(open duration elapsed)-> HALF_OPEN: one trial call;
 * success -> CLOSED, failure -> OPEN. A trial that never reports back is replaced after another open duration.
 */
public final class CircuitBreaker {
    public enum State { CLOSED, OPEN, HALF_OPEN }

    private record Snapshot(State state, int failures, Instant since) { }

    private static final Snapshot CLOSED_CLEAN = new Snapshot(State.CLOSED, 0, Instant.EPOCH);

    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;
    private final AtomicReference<Snapshot> ref = new AtomicReference<>(CLOSED_CLEAN);

    public CircuitBreaker(int failureThreshold, Duration openDuration, Clock clock) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be at least 1");
        }
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
    }

    /** true if the caller may try the protected resource now. */
    public boolean allowRequest() {
        while (true) {
            Snapshot s = ref.get();
            if (s.state() == State.CLOSED) {
                return true;
            }
            Instant now = clock.instant();
            if (now.isBefore(s.since().plus(openDuration))) {
                return false;
            }
            if (ref.compareAndSet(s, new Snapshot(State.HALF_OPEN, 0, now))) {
                return true; // this caller is the single trial
            }
        }
    }

    public void recordSuccess() {
        if (ref.get() != CLOSED_CLEAN) { // avoid a write on the hot path when nothing changes
            ref.set(CLOSED_CLEAN);
        }
    }

    public void recordFailure() {
        while (true) {
            Snapshot s = ref.get();
            Snapshot next;
            if (s.state() == State.CLOSED && s.failures() + 1 < failureThreshold) {
                next = new Snapshot(State.CLOSED, s.failures() + 1, s.since());
            } else {
                next = new Snapshot(State.OPEN, 0, clock.instant());
            }
            if (ref.compareAndSet(s, next)) {
                return;
            }
        }
    }

    public State state() {
        return ref.get().state();
    }

    public boolean isOpen() {
        return ref.get().state() != State.CLOSED;
    }
}
