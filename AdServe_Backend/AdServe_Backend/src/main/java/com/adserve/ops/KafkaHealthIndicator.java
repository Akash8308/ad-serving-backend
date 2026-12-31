package com.adserve.ops;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Kafka carries tracking events: while it is down impressions get 503 and clicks queue in the outbox, but serving
 * keeps working, so it reports DEGRADED rather than DOWN (LLD section 9.2). The result is cached for 5 s so a busy
 * health endpoint cannot hammer the brokers.
 */
public class KafkaHealthIndicator implements HealthIndicator, DisposableBean {
    private static final Duration CACHE_FOR = Duration.ofSeconds(5);
    private static final int TIMEOUT_MS = 500;

    private final AdminClient admin;
    private final Clock clock;
    private volatile Health cached;
    private volatile Instant cachedAt = Instant.EPOCH;

    public KafkaHealthIndicator(Map<String, Object> adminConfig, Clock clock) {
        this.admin = AdminClient.create(adminConfig);
        this.clock = clock;
    }

    @Override
    public Health health() {
        Instant now = clock.instant();
        Health current = cached;
        if (current != null && now.isBefore(cachedAt.plus(CACHE_FOR)) && !now.isBefore(cachedAt)) {
            return current;
        }
        Health fresh = check();
        cached = fresh;
        cachedAt = now;
        return fresh;
    }

    private Health check() {
        try {
            int nodes = admin.describeCluster(new DescribeClusterOptions().timeoutMs(TIMEOUT_MS))
                    .nodes().get(TIMEOUT_MS, TimeUnit.MILLISECONDS).size();
            return Health.up().withDetail("nodes", nodes).build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return degraded(e);
        } catch (Exception e) {
            return degraded(e);
        }
    }

    private static Health degraded(Exception e) {
        return Health.status(RedisHealthIndicator.DEGRADED).withDetail("error", e.getClass().getSimpleName())
                .withDetail("impact", "impressions rejected with 503; clicks queue in the outbox").build();
    }

    @Override
    public void destroy() {
        admin.close(Duration.ofSeconds(1));
    }
}
