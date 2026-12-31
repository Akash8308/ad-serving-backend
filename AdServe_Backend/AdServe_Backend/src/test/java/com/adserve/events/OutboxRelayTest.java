package com.adserve.events;

import com.adserve.events.outbox.OutboxMaintenance;
import com.adserve.events.outbox.OutboxRelay;
import com.adserve.testsupport.MockKafka;
import com.adserve.testsupport.TestPostgres;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.NotLeaderOrFollowerException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The transactional outbox relay against real PostgreSQL and a mock producer (LLD section 7.2, TRK-08). */
class OutboxRelayTest {
    private static HikariDataSource ds;
    private static NamedParameterJdbcTemplate jdbc;
    private SimpleMeterRegistry registry;

    @BeforeAll
    static void start() {
        ds = TestPostgres.newDatabase(8);
        jdbc = new NamedParameterJdbcTemplate(ds);
    }

    @AfterAll
    static void stop() {
        ds.close();
    }

    @BeforeEach
    void clean() {
        TestPostgres.truncateAll(ds);
        registry = new SimpleMeterRegistry();
    }

    private static MockProducer<String, String> producer(boolean autoComplete) {
        return new MockKafka.Producer(autoComplete);
    }

    private OutboxRelay relay(MockProducer<String, String> producer, int batch, Duration timeout) {
        return new OutboxRelay(jdbc, new JdbcTransactionManager(ds),
                MockKafka.template(producer), Clock.fixed(NOW, ZoneOffset.UTC), batch,
                timeout, registry);
    }

    private void insert(String eventId) {
        jdbc.update("""
                INSERT INTO outbox (event_id, topic, event_key, payload)
                VALUES (:e, 'tracking.v1', :k, CAST(:p AS jsonb))
                """, new MapSqlParameterSource("e", eventId).addValue("k", "key-" + eventId)
                .addValue("p", "{\"eventId\":\"" + eventId + "\"}"));
    }

    private long unpublished() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Map.of(), Long.class);
    }

    @Test
    void publishesInIdOrderAndMarksRowsSent() {
        for (int i = 1; i <= 5; i++) {
            insert("e" + i);
        }
        MockProducer<String, String> producer = producer(true);
        OutboxRelay relay = relay(producer, 3, Duration.ofSeconds(1));
        assertEquals(3, relay.relayOnce());
        assertEquals(2, relay.relayOnce());
        assertEquals(0, relay.relayOnce());
        assertEquals(List.of("key-e1", "key-e2", "key-e3", "key-e4", "key-e5"),
                producer.history().stream().map(ProducerRecord::key).toList());
        ProducerRecord<String, String> first = producer.history().get(0);
        assertEquals("tracking.v1", first.topic());
        assertEquals("{\"eventId\": \"e1\"}", first.value()); // jsonb normalises whitespace
        assertEquals(0, unpublished());
        assertEquals(OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC), jdbc.queryForObject(
                "SELECT max(published_at) FROM outbox", Map.of(), OffsetDateTime.class));
        assertEquals(5, registry.get("adserve.outbox.published").counter().count());
    }

    // TRK-08: a crash after sending but before marking means the row is sent again; the consumer dedupes by event id.
    @Test
    void unmarkedRowsAreSentAgainOnTheNextRun() {
        insert("e1");
        MockProducer<String, String> producer = producer(true);
        OutboxRelay relay = relay(producer, 10, Duration.ofSeconds(1));
        assertEquals(1, relay.relayOnce());
        jdbc.update("UPDATE outbox SET published_at = NULL", Map.of()); // as if the mark never committed
        assertEquals(1, relay.relayOnce());
        assertEquals(2, producer.history().size());
        assertEquals(producer.history().get(0).value(), producer.history().get(1).value());
    }

    @Test
    void onlyAcknowledgedRowsAreMarked() throws Exception {
        insert("e1");
        insert("e2");
        insert("e3");
        MockProducer<String, String> producer = producer(false);
        OutboxRelay relay = relay(producer, 10, Duration.ofSeconds(5));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> run = pool.submit(relay::relayOnce);
            while (producer.history().size() < 3) {
                Thread.onSpinWait();
            }
            producer.completeNext();
            producer.errorNext(new NotLeaderOrFollowerException("injected"));
            producer.completeNext();
            assertEquals(2, run.get());
        }
        assertEquals(List.of("e2"), jdbc.queryForList(
                "SELECT event_id FROM outbox WHERE published_at IS NULL", Map.of(), String.class));
        assertEquals(1, registry.get("adserve.outbox.publish.failures").counter().count());
    }

    @Test
    void anUnreachableBrokerLeavesEverythingForTheNextRun() {
        insert("e1");
        insert("e2");
        MockProducer<String, String> producer = producer(true);
        producer.sendException = new org.apache.kafka.common.KafkaException("injected: broker unreachable");
        assertEquals(0, relay(producer, 10, Duration.ofSeconds(1)).relayOnce());
        assertEquals(2, unpublished());
    }

    @Test
    void maintenanceReportsLagAndPurgesOldRows() {
        insert("old");
        insert("pending");
        jdbc.update("UPDATE outbox SET published_at = :t WHERE event_id = 'old'",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC).minusDays(8)));
        jdbc.update("UPDATE outbox SET created_at = now() - interval '42 seconds' WHERE event_id = 'pending'", Map.of());
        jdbc.update("INSERT INTO processed_events (event_id, processed_at) VALUES ('p-old', :t), ('p-new', :n)",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC).minusDays(8))
                        .addValue("n", OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC)));
        OutboxMaintenance maintenance = new OutboxMaintenance(jdbc, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofDays(7), Duration.ofDays(7), registry);

        maintenance.refreshGauges();
        assertEquals(1, maintenance.pending()); // 'old' is published; only 'pending' counts
        double lag = maintenance.lagSeconds();
        assertTrue(lag >= 42 && lag < 120, "lag was " + lag);
        assertEquals(1.0, registry.get("adserve.outbox.pending").gauge().value());

        assertEquals(2, maintenance.purge());
        assertEquals(List.of("pending"), jdbc.queryForList("SELECT event_id FROM outbox", Map.of(), String.class));
        assertEquals(List.of("p-new"), jdbc.queryForList("SELECT event_id FROM processed_events", Map.of(), String.class));
    }
}
