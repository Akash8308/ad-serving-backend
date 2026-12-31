package com.adserve.testsupport;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.mock.MockProducerFactory;

import java.time.Duration;

/** In-memory Kafka producer for adapter tests. */
public final class MockKafka {
    private MockKafka() {
    }

    /**
     * A {@link MockProducer} that survives {@code close()}. KafkaTemplate closes a non-transactional producer after
     * every send; Boot's real factory hands out a close-safe wrapper, but MockProducerFactory returns the mock itself.
     */
    public static final class Producer extends MockProducer<String, String> {
        public Producer(boolean autoComplete) {
            super(autoComplete, new StringSerializer(), new StringSerializer());
        }

        @Override
        public void close() {
        }

        @Override
        public void close(Duration timeout) {
        }
    }

    public static KafkaTemplate<String, String> template(MockProducer<String, String> producer) {
        return new KafkaTemplate<>(new MockProducerFactory<>(() -> producer));
    }
}
