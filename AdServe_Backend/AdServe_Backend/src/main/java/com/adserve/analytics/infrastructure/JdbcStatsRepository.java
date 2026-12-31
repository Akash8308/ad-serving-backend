package com.adserve.analytics.infrastructure;

import com.adserve.analytics.domain.DailyStats;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.shared.CampaignId;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Daily impression/click counters (LLD section 7.4). applyOnce records the event id and bumps the counters in one
 * transaction, so a redelivered event (outbox re-send, consumer retry, rebalance) is counted exactly once (ANL-03).
 */
public final class JdbcStatsRepository implements StatsRepository {
    private static final String MARK_PROCESSED = """
            INSERT INTO processed_events (event_id, processed_at) VALUES (:eventId, :now)
            ON CONFLICT (event_id) DO NOTHING
            """;
    private static final String BUMP = """
            INSERT INTO campaign_daily_stats (campaign_id, day, impressions, clicks) VALUES (:cid, :day, :i, :c)
            ON CONFLICT (campaign_id, day) DO UPDATE
               SET impressions = campaign_daily_stats.impressions + EXCLUDED.impressions,
                   clicks      = campaign_daily_stats.clicks      + EXCLUDED.clicks
            """;
    private static final String RANGE = """
            SELECT day, impressions, clicks FROM campaign_daily_stats
             WHERE campaign_id = :cid AND day BETWEEN :from AND :to
             ORDER BY day
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    public JdbcStatsRepository(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.clock = clock;
    }

    @Override
    public boolean applyOnce(String eventId, CampaignId campaignId, LocalDate day, long impressions, long clicks) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("eventId", eventId)
                .addValue("now", clock.instant().atOffset(ZoneOffset.UTC))
                .addValue("cid", campaignId.value())
                .addValue("day", day)
                .addValue("i", impressions)
                .addValue("c", clicks);
        Boolean applied = tx.execute(s -> {
            if (jdbc.update(MARK_PROCESSED, p) == 0) {
                return false; // seen before
            }
            jdbc.update(BUMP, p);
            return true;
        });
        return Boolean.TRUE.equals(applied);
    }

    @Override
    public List<DailyStats> daily(CampaignId campaignId, LocalDate from, LocalDate to) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("cid", campaignId.value()).addValue("from", from).addValue("to", to);
        return jdbc.query(RANGE, p, (rs, n) -> new DailyStats(rs.getObject("day", LocalDate.class),
                rs.getLong("impressions"), rs.getLong("clicks")));
    }
}
