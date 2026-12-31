package com.adserve.serving.infrastructure;

import com.adserve.testsupport.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitBreakerTest {
    private final MutableClock clock = new MutableClock(NOW);
    private final CircuitBreaker breaker = new CircuitBreaker(3, Duration.ofSeconds(5), clock);

    @Test
    void opensAfterTheThresholdOfConsecutiveFailures() {
        breaker.recordFailure();
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
        assertTrue(breaker.allowRequest());
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
        assertFalse(breaker.allowRequest());
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        breaker.recordFailure();
        breaker.recordFailure();
        breaker.recordSuccess();
        breaker.recordFailure();
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void afterTheOpenDurationExactlyOneTrialIsAllowed() {
        tripOpen();
        clock.advance(Duration.ofSeconds(4));
        assertFalse(breaker.allowRequest());
        clock.advance(Duration.ofSeconds(1));
        assertTrue(breaker.allowRequest());
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.state());
        assertFalse(breaker.allowRequest(), "only one trial while half-open");
    }

    @Test
    void aSuccessfulTrialClosesAndAFailedTrialReopens() {
        tripOpen();
        clock.advance(Duration.ofSeconds(5));
        assertTrue(breaker.allowRequest());
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.state());
        assertFalse(breaker.allowRequest());

        clock.advance(Duration.ofSeconds(5));
        assertTrue(breaker.allowRequest());
        breaker.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.state());
        assertFalse(breaker.isOpen());
        assertTrue(breaker.allowRequest());
    }

    @Test
    void concurrentCallersGetASingleTrial() throws Exception {
        tripOpen();
        clock.advance(Duration.ofSeconds(5));
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < 64; i++) {
                pool.submit(() -> {
                    go.await();
                    if (breaker.allowRequest()) {
                        allowed.incrementAndGet();
                    }
                    return null;
                });
            }
            go.countDown();
        }
        assertEquals(1, allowed.get());
    }

    @Test
    void rejectsANonPositiveThreshold() {
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreaker(0, Duration.ofSeconds(1), clock));
    }

    private void tripOpen() {
        for (int i = 0; i < 3; i++) {
            breaker.recordFailure();
        }
        assertTrue(breaker.isOpen());
    }
}
