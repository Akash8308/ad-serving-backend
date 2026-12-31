package com.adserve.ops;

import com.adserve.testsupport.MutableClock;
import com.adserve.testsupport.TestRedis;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;
import java.util.Map;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OPS-03: an unreachable optional dependency reports DEGRADED (served as HTTP 200), never DOWN. */
class HealthIndicatorsTest {

    @Test
    void redisIsUpWhenItAnswersPing() {
        LettuceConnectionFactory factory = TestRedis.connectionFactory();
        try {
            Health health = new RedisHealthIndicator(factory).health();
            assertEquals(Status.UP, health.getStatus());
            assertEquals("PONG", health.getDetails().get("ping"));
        } finally {
            factory.destroy();
        }
    }

    @Test
    void anUnreachableRedisIsDegraded() {
        LettuceConnectionFactory factory = TestRedis.connectionFactory(TestRedis.freePort());
        try {
            Health health = new RedisHealthIndicator(factory).health();
            assertEquals(RedisHealthIndicator.DEGRADED, health.getStatus());
            assertTrue(health.getDetails().containsKey("impact"));
        } finally {
            factory.destroy();
        }
    }

    @Test
    void anUnreachableKafkaIsDegradedQuicklyAndTheResultIsCached() {
        MutableClock clock = new MutableClock(NOW);
        KafkaHealthIndicator indicator = new KafkaHealthIndicator(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:" + TestRedis.freePort(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 500,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 1000), clock);
        try {
            long start = System.nanoTime();
            Health first = indicator.health();
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0,
                    "the probe is bounded so /actuator/health stays fast");
            assertEquals(RedisHealthIndicator.DEGRADED, first.getStatus());

            clock.advance(Duration.ofSeconds(2));
            assertSame(first, indicator.health(), "cached for 5 s");
            clock.advance(Duration.ofSeconds(4));
            Health second = indicator.health();
            assertEquals(RedisHealthIndicator.DEGRADED, second.getStatus());
            assertTrue(first != second, "re-checked after the cache window");
        } finally {
            indicator.destroy();
        }
    }
}
