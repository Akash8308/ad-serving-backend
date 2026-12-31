package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** adserve.events.*: Kafka tracking pipeline, transactional outbox and retention (9.4, 9.5, 12). */
@ConfigurationProperties(prefix = "adserve.events")
public record EventsProperties(
        @DefaultValue("tracking.v1") String topic,
        @DefaultValue("tracking.v1.dlt") String deadLetterTopic,
        @DefaultValue("6") int partitions,
        @DefaultValue("1") short replicationFactor,
        @DefaultValue("300ms") Duration impressionPublishTimeout,
        @DefaultValue("200ms") Duration outboxPollInterval,
        @DefaultValue("100") int outboxBatchSize,
        @DefaultValue("2s") Duration outboxSendTimeout,
        @DefaultValue("1d") Duration outboxRetention,
        @DefaultValue("7d") Duration processedEventsRetention,
        @DefaultValue("1h") Duration purgeInterval,
        @DefaultValue("5s") Duration lagRefreshInterval,
        @DefaultValue("3") int consumerMaxRetries,
        @DefaultValue("200ms") Duration consumerInitialBackoff) {
}
