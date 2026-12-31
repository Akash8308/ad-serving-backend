package com.adserve.tracking.infrastructure;

import com.adserve.events.TrackingMessage;
import com.adserve.events.TrackingMessageCodec;
import com.adserve.tracking.domain.EventBusUnavailable;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingToken;
import org.apache.kafka.common.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes impressions straight to Kafka and waits for the broker ack (LLD section 7.2). If the ack does not arrive
 * in time the beacon gets a 503 and retries; the deterministic event id makes the retry harmless (TRK-06).
 */
public final class KafkaTrackingEventPublisher implements TrackingEventPublisher {
    private final KafkaTemplate<String, String> kafka;
    private final TrackingMessageCodec codec;
    private final String topic;
    private final Duration timeout;

    public KafkaTrackingEventPublisher(KafkaTemplate<String, String> kafka, TrackingMessageCodec codec, String topic,
                                       Duration timeout) {
        this.kafka = kafka;
        this.codec = codec;
        this.topic = topic;
        this.timeout = timeout;
    }

    @Override
    public void publishImpression(TrackingToken token, Instant occurredAt) {
        TrackingMessage message = TrackingMessage.impression(token, occurredAt);
        CompletableFuture<SendResult<String, String>> future = null;
        try {
            future = kafka.send(topic, message.key(), codec.encode(message));
            future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(e);
        } catch (TimeoutException e) {
            future.cancel(false);
            throw unavailable(e);
        } catch (ExecutionException | KafkaException e) {
            throw unavailable(e);
        }
    }

    private static EventBusUnavailable unavailable(Exception cause) {
        EventBusUnavailable e = new EventBusUnavailable("tracking event bus unavailable");
        e.initCause(cause);
        return e;
    }
}
