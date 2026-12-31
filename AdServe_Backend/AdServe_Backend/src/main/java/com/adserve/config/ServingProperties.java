package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** adserve.serving.*: bounded work per serve (6.1), cache (8) and per-dependency timeouts (6.4). */
@ConfigurationProperties(prefix = "adserve.serving")
public record ServingProperties(
        @DefaultValue("3") int maxReservationAttempts,
        @DefaultValue("30s") Duration candidateCacheTtl,
        @DefaultValue("30ms") Duration redisTimeout,
        @DefaultValue("200ms") Duration dbTimeout,
        @DefaultValue("10") int dbFallbackMaxConcurrency,
        @DefaultValue("5") int breakerFailureThreshold,
        @DefaultValue("5s") Duration breakerOpenDuration) {
}
