package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** adserve.budget.*: reservation TTL (= attribution window, A4) and the expiry sweeper (UC-13). */
@ConfigurationProperties(prefix = "adserve.budget")
public record BudgetProperties(
        @DefaultValue("10m") Duration reservationTtl,
        @DefaultValue("30s") Duration expirySweepInterval,
        @DefaultValue("1000") int expirySweepBatchSize) {
}
