package com.adserve.tracking;

import com.adserve.events.TrackingMessageCodec;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.testsupport.MockKafka;
import com.adserve.tracking.domain.EventBusUnavailable;
import com.adserve.tracking.domain.TrackingToken;
import com.adserve.tracking.infrastructure.KafkaTrackingEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.NotLeaderOrFollowerException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TRK-06 at the adapter: any failure to get a broker acknowledgement is EventBusUnavailable (503). */
class KafkaTrackingEventPublisherTest {
    private final TrackingMessageCodec codec = new TrackingMessageCodec(new ObjectMapper());
    private final TrackingToken token = new TrackingToken(ReservationId.newId(), CampaignId.newId(), AdId.newId(),
            "pub-101", NOW.plusSeconds(600));

    private static MockProducer<String, String> producer(boolean autoComplete) {
        return new MockKafka.Producer(autoComplete);
    }

    private KafkaTrackingEventPublisher publisher(MockProducer<String, String> producer, Duration timeout) {
        return new KafkaTrackingEventPublisher(MockKafka.template(producer), codec,
                "tracking.v1", timeout);
    }

    @Test
    void anAcknowledgedImpressionIsKeyedByReservation() {
        MockProducer<String, String> producer = producer(true);
        publisher(producer, Duration.ofSeconds(1)).publishImpression(token, NOW);
        assertEquals(1, producer.history().size());
        ProducerRecord<String, String> record = producer.history().get(0);
        assertEquals("tracking.v1", record.topic());
        assertEquals(token.reservationId().toString(), record.key());
        assertEquals(token.impressionEventId(), codec.decode(record.value()).eventId());
    }

    @Test
    void aBrokerErrorIsEventBusUnavailable() throws Exception {
        MockProducer<String, String> producer = producer(false);
        KafkaTrackingEventPublisher publisher = publisher(producer, Duration.ofSeconds(5));
        Thread broker = Thread.ofPlatform().start(() -> {
            while (producer.history().isEmpty()) {
                Thread.onSpinWait();
            }
            producer.errorNext(new NotLeaderOrFollowerException("injected"));
        });
        EventBusUnavailable e = assertThrows(EventBusUnavailable.class, () -> publisher.publishImpression(token, NOW));
        assertTrue(e.getCause() != null);
        broker.join(TimeUnit.SECONDS.toMillis(5));
    }

    @Test
    void noAcknowledgementWithinTheTimeoutIsEventBusUnavailable() {
        MockProducer<String, String> producer = producer(false); // never completes
        long start = System.nanoTime();
        assertThrows(EventBusUnavailable.class,
                () -> publisher(producer, Duration.ofMillis(150)).publishImpression(token, NOW));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3), "bounded by the configured timeout");
    }

    @Test
    void aSynchronousSendFailureIsEventBusUnavailable() {
        MockProducer<String, String> producer = producer(true);
        producer.sendException = new KafkaException("injected: metadata not available after max.block.ms");
        assertThrows(EventBusUnavailable.class,
                () -> publisher(producer, Duration.ofSeconds(1)).publishImpression(token, NOW));
    }
}
