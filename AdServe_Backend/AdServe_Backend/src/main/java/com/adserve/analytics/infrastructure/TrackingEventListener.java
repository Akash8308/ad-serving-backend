package com.adserve.analytics.infrastructure;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.events.TrackingMessage;
import com.adserve.events.TrackingMessageCodec;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.annotation.KafkaListener;

/**
 * Kafka consumer that folds tracking events into the daily stats (LLD section 7.4). Exceptions propagate to the
 * container's error handler: database errors are retried with backoff, malformed messages go straight to the DLT.
 * The offset is committed only after this method returns, i.e. after the stats transaction committed.
 */
public class TrackingEventListener {
    private final TrackingMessageCodec codec;
    private final ApplyTrackingEventUseCase apply;
    private final MeterRegistry registry;

    public TrackingEventListener(TrackingMessageCodec codec, ApplyTrackingEventUseCase apply, MeterRegistry registry) {
        this.codec = codec;
        this.apply = apply;
        this.registry = registry;
    }

    @KafkaListener(id = "tracking-stats", topics = "${adserve.events.topic:tracking.v1}", groupId = "adserve-analytics")
    public void onMessage(String payload) {
        TrackingMessage message = codec.decode(payload);
        boolean applied = apply.apply(message.toEvent());
        Counter.builder("adserve.events.consumed")
                .tag("type", message.type().name())
                .tag("result", applied ? "applied" : "duplicate")
                .register(registry)
                .increment();
    }
}
