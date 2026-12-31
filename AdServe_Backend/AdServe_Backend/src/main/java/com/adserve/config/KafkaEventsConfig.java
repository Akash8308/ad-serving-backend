package com.adserve.config;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.analytics.infrastructure.TrackingEventListener;
import com.adserve.events.MalformedTrackingMessage;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.events.outbox.OutboxMaintenance;
import com.adserve.events.outbox.OutboxRelay;
import com.adserve.ops.KafkaHealthIndicator;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.infrastructure.KafkaTrackingEventPublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/** Every profile except "memory": the Kafka tracking pipeline (LLD section 7). */
@Configuration
@Profile("!memory")
public class KafkaEventsConfig {

    @Bean
    NewTopic trackingTopic(EventsProperties events) {
        return TopicBuilder.name(events.topic()).partitions(events.partitions())
                .replicas(events.replicationFactor()).build();
    }

    @Bean
    NewTopic trackingDeadLetterTopic(EventsProperties events) {
        return TopicBuilder.name(events.deadLetterTopic()).partitions(events.partitions())
                .replicas(events.replicationFactor()).build();
    }

    @Bean
    TrackingEventPublisher trackingEventPublisher(KafkaTemplate<String, String> kafka, TrackingMessageCodec codec,
                                                  EventsProperties events) {
        return new KafkaTrackingEventPublisher(kafka, codec, events.topic(), events.impressionPublishTimeout());
    }

    @Bean
    OutboxRelay outboxRelay(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                            KafkaTemplate<String, String> kafka, Clock clock, EventsProperties events,
                            MeterRegistry registry) {
        return new OutboxRelay(jdbc, transactions, kafka, clock, events.outboxBatchSize(), events.outboxSendTimeout(),
                registry);
    }

    @Bean
    OutboxMaintenance outboxMaintenance(NamedParameterJdbcTemplate jdbc, Clock clock, EventsProperties events,
                                        MeterRegistry registry) {
        return new OutboxMaintenance(jdbc, clock, events.outboxRetention(), events.processedEventsRetention(),
                registry);
    }

    @Bean
    TrackingEventListener trackingEventListener(TrackingMessageCodec codec, ApplyTrackingEventUseCase apply,
                                                MeterRegistry registry) {
        return new TrackingEventListener(codec, apply, registry);
    }

    /**
     * Picked up by Boot's listener container factory: retries with exponential backoff, then dead-letters the record
     * to the DLT (broker-chosen partition) so one bad record cannot block its partition (ANL-05).
     */
    @Bean
    CommonErrorHandler trackingErrorHandler(KafkaTemplate<String, String> kafka, EventsProperties events,
                                            MeterRegistry registry) {
        Counter deadLetters = Counter.builder("adserve.events.dead.letter").register(registry);
        DeadLetterPublishingRecoverer publisher = new DeadLetterPublishingRecoverer(kafka,
                (record, e) -> new TopicPartition(events.deadLetterTopic(), -1));
        ConsumerRecordRecoverer recoverer = (record, e) -> {
            publisher.accept(record, e);
            deadLetters.increment();
        };
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(events.consumerMaxRetries());
        backOff.setInitialInterval(events.consumerInitialBackoff().toMillis());
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(Math.max(events.consumerInitialBackoff().toMillis(), 10_000));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(MalformedTrackingMessage.class);
        return handler;
    }

    @Bean
    KafkaHealthIndicator kafkaHealthIndicator(KafkaAdmin admin, Clock clock) {
        Map<String, Object> config = new HashMap<>(admin.getConfigurationProperties());
        config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 500);
        config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 1000);
        config.put(AdminClientConfig.CLIENT_ID_CONFIG, "adserve-health");
        return new KafkaHealthIndicator(config, clock);
    }
}
