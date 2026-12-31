package com.adserve.events.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Housekeeping for the event tables (LLD section 7.3): purges published outbox rows and old idempotency keys in
 * bounded chunks, and keeps the outbox backlog gauges current.
 */
public class OutboxMaintenance {
    private static final Logger LOG = Logger.getLogger(OutboxMaintenance.class.getName());
    static final int CHUNK = 10_000;

    static final String PURGE_OUTBOX = """
            DELETE FROM outbox WHERE id IN (
                SELECT id FROM outbox WHERE published_at IS NOT NULL AND published_at < :cutoff LIMIT :chunk)
            """;
    static final String PURGE_PROCESSED = """
            DELETE FROM processed_events WHERE event_id IN (
                SELECT event_id FROM processed_events WHERE processed_at < :cutoff LIMIT :chunk)
            """;
    /** created_at is written by the database clock, so the lag is computed with the database clock too. */
    static final String BACKLOG = """
            SELECT count(*) AS pending,
                   COALESCE(GREATEST(EXTRACT(EPOCH FROM (now() - min(created_at))), 0), 0) AS lag
              FROM outbox WHERE published_at IS NULL
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final Duration outboxRetention;
    private final Duration processedRetention;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicReference<Double> lagSeconds = new AtomicReference<>(0.0);

    public OutboxMaintenance(NamedParameterJdbcTemplate jdbc, Clock clock, Duration outboxRetention,
                             Duration processedRetention, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.outboxRetention = outboxRetention;
        this.processedRetention = processedRetention;
        Gauge.builder("adserve.outbox.pending", pending, AtomicLong::doubleValue).register(registry);
        Gauge.builder("adserve.outbox.lag.seconds", lagSeconds, AtomicReference::get).register(registry);
    }

    /** Deletes expired rows; returns the total number removed. Each chunk commits on its own. */
    public long purge() {
        long outbox = purge(PURGE_OUTBOX, outboxRetention);
        long processed = purge(PURGE_PROCESSED, processedRetention);
        if (outbox + processed > 0) {
            LOG.log(Level.INFO, "purged {0} outbox rows and {1} processed-event keys",
                    new Object[] {outbox, processed});
        }
        return outbox + processed;
    }

    public void refreshGauges() {
        jdbc.query(BACKLOG, new MapSqlParameterSource(), rs -> {
            pending.set(rs.getLong("pending"));
            lagSeconds.set(rs.getDouble("lag"));
        });
    }

    public long pending() {
        return pending.get();
    }

    public double lagSeconds() {
        return lagSeconds.get();
    }

    private long purge(String sql, Duration retention) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("cutoff", OffsetDateTime.ofInstant(clock.instant().minus(retention), ZoneOffset.UTC))
                .addValue("chunk", CHUNK);
        long total = 0;
        int deleted;
        do {
            deleted = jdbc.update(sql, p);
            total += deleted;
        } while (deleted == CHUNK);
        return total;
    }
}
