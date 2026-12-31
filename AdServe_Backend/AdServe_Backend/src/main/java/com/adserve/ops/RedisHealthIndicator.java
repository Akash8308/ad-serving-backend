package com.adserve.ops;

import org.springframework.boot.actuate.health.AbstractHealthIndicator;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * Redis is a cache: losing it slows serving down (database fallback) but does not stop it, so it reports
 * DEGRADED rather than DOWN (LLD section 9.2). The Lettuce command timeout bounds the PING.
 */
public class RedisHealthIndicator extends AbstractHealthIndicator {
    public static final Status DEGRADED = new Status("DEGRADED");

    private final RedisConnectionFactory connections;

    public RedisHealthIndicator(RedisConnectionFactory connections) {
        super("Redis health check failed");
        this.connections = connections;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        try (RedisConnection connection = connections.getConnection()) {
            String pong = connection.ping();
            builder.up().withDetail("ping", pong == null ? "" : pong);
        } catch (RuntimeException e) {
            builder.status(DEGRADED).withDetail("error", e.getClass().getSimpleName())
                    .withDetail("impact", "serving falls back to the database");
        }
    }
}
