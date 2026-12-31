package com.adserve.serving.infrastructure;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class SingleFlightTest {
    private final SingleFlight<String, String> flight = new SingleFlight<>();

    @Test
    void callersThatArriveDuringALoadShareItsResult() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<Object> results = new ConcurrentLinkedQueue<>();

        Thread leader = Thread.ofPlatform().start(() -> results.add(flight.run("k", () -> {
            loads.incrementAndGet();
            loading.countDown();
            await(release);
            return "value";
        })));
        assertTrue(loading.await(5, TimeUnit.SECONDS));
        assertEquals(1, flight.inFlight());

        List<Thread> followers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            followers.add(Thread.ofPlatform().start(() -> results.add(flight.run("k", () -> {
                loads.incrementAndGet();
                return "other";
            }))));
        }
        followers.forEach(SingleFlightTest::awaitParked); // every follower is blocked on the leader's future
        release.countDown();
        leader.join();
        for (Thread t : followers) {
            t.join();
        }

        assertEquals(1, loads.get());
        assertEquals(21, results.size());
        assertTrue(results.stream().allMatch("value"::equals));
        assertEquals(0, flight.inFlight());
    }

    @Test
    void theLeadersFailureReachesFollowersUnwrappedAndIsNotCached() throws Exception {
        IllegalStateException boom = new IllegalStateException("boom");
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();

        Thread leader = Thread.ofPlatform().start(() -> {
            try {
                flight.run("k", () -> {
                    loading.countDown();
                    await(release);
                    throw boom;
                });
            } catch (RuntimeException e) {
                errors.add(e);
            }
        });
        assertTrue(loading.await(5, TimeUnit.SECONDS));
        Thread follower = Thread.ofPlatform().start(() -> {
            try {
                flight.run("k", () -> "never");
            } catch (RuntimeException e) {
                errors.add(e);
            }
        });
        awaitParked(follower);
        release.countDown();
        leader.join();
        follower.join();

        assertEquals(2, errors.size());
        errors.forEach(e -> assertSame(boom, e));
        assertEquals(0, flight.inFlight());
        assertEquals("fresh", flight.run("k", () -> "fresh"));
    }

    @Test
    void differentKeysLoadIndependently() {
        assertEquals("a", flight.run("a", () -> "a"));
        assertEquals("b", flight.run("b", () -> "b"));
        assertEquals("again", flight.run("a", () -> "again"));
        assertEquals(0, flight.inFlight());
    }

    private static void awaitParked(Thread t) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (t.getState() != Thread.State.WAITING) {
            if (System.nanoTime() > deadline) {
                fail("thread did not block on the in-flight load: " + t.getState());
            }
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
