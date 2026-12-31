package com.adserve.events.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Transactional-outbox relay (LLD section 7.3): moves click events written inside the settle transaction to Kafka.
 * At-least-once: a crash between send and commit re-sends rows, which the idempotent consumer absorbs (TRK-08).
 * {@code FOR UPDATE SKIP LOCKED} lets every replica run the relay without sending the same row twice.
 */
public class OutboxRelay {
    private static final Logger LOG = Logger.getLogger(OutboxRelay.class.getName());
    private static final long STATEMENT_TIMEOUT_MS = 5_000;

    static final String CLAIM = """
            SELECT id, topic, event_key, payload::text AS payload FROM outbox
             WHERE published_at IS NULL ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED
            """;
    static final String MARK_PUBLISHED = "UPDATE outbox SET published_at = :now WHERE id IN (:ids)";

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final Clock clock;
    private final int batchSize;
    private final Duration sendTimeout;
    private final Counter published;
    private final Counter failures;

    public OutboxRelay(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                       KafkaTemplate<String, String> kafka, Clock clock, int batchSize, Duration sendTimeout,
                       MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.kafka = kafka;
        this.clock = clock;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
        this.published = Counter.builder("adserve.outbox.published").register(registry);
        this.failures = Counter.builder("adserve.outbox.publish.failures").register(registry);
    }

    /** Publishes one batch; returns how many rows were sent and marked published. */
    public int relayOnce() {
        Integer sent = tx.execute(status -> {
            jdbc.getJdbcOperations().execute("SET LOCAL statement_timeout = " + STATEMENT_TIMEOUT_MS);
            List<Row> rows = jdbc.query(CLAIM, new MapSqlParameterSource("batch", batchSize),
                    (rs, i) -> new Row(rs.getLong("id"), rs.getString("topic"), rs.getString("event_key"),
                            rs.getString("payload")));
            if (rows.isEmpty()) {
                return 0;
            }
            List<Long> ok = send(rows);
            if (!ok.isEmpty()) {
                jdbc.update(MARK_PUBLISHED, new MapSqlParameterSource()
                        .addValue("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                        .addValue("ids", ok));
            }
            return ok.size();
        });
        int count = sent == null ? 0 : sent;
        published.increment(count);
        return count;
    }

    private List<Long> send(List<Row> rows) {
        List<CompletableFuture<SendResult<String, String>>> futures = new ArrayList<>(rows.size());
        for (Row row : rows) {
            try {
                futures.add(kafka.send(row.topic(), row.key(), row.payload()));
            } catch (RuntimeException e) {
                // Broker unreachable (max.block.ms elapsed): stop here instead of blocking once per remaining row.
                LOG.log(Level.FINE, "outbox send failed; remaining rows wait for the next run", e);
                break;
            }
        }
        long deadline = System.nanoTime() + sendTimeout.toNanos();
        List<Long> ok = new ArrayList<>(futures.size());
        for (int i = 0; i < futures.size(); i++) {
            CompletableFuture<SendResult<String, String>> f = futures.get(i);
            try {
                f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                ok.add(rows.get(i).id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException e) {
                LOG.log(Level.FINE, "outbox row " + rows.get(i).id() + " not acknowledged", e);
            }
        }
        failures.increment(rows.size() - ok.size());
        return ok;
    }

    private record Row(long id, String topic, String key, String payload) { }
}
