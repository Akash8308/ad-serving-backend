package com.adserve.serving.infrastructure;

import com.adserve.serving.domain.ServableAd;
import com.adserve.serving.domain.ServableCampaign;
import com.adserve.shared.AdFormat;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.CampaignSchedule;
import com.adserve.shared.Money;
import com.adserve.shared.TargetingRules;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Loads every campaign that could serve a (format, region) slot (LLD section 6.1). Campaigns that have not started
 * yet are included on purpose so the cached list stays valid as start times pass; the policy checks the schedule.
 */
public final class JdbcCandidateQuery {
    private static final String SQL = """
            SELECT c.id, c.bid_minor, c.currency, c.start_at, c.end_at,
                   c.keywords, c.categories, c.regions, c.audience_segments,
                   a.id AS ad_id, a.format, a.headline, a.creative_url, a.destination_url
              FROM campaigns c JOIN ads a ON a.campaign_id = c.id
             WHERE c.status = 'ACTIVE' AND c.end_at > :now AND a.format = :format
               AND (cardinality(c.regions) = 0 OR :region = ANY(c.regions) OR :country = ANY(c.regions))
             ORDER BY c.id, a.id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate readTx;
    private final long statementTimeoutMillis;

    public JdbcCandidateQuery(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactions,
                              Duration statementTimeout) {
        this.jdbc = jdbc;
        this.readTx = new TransactionTemplate(transactions);
        this.readTx.setReadOnly(true);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.statementTimeoutMillis = Math.max(1, statementTimeout.toMillis());
    }

    public List<ServableCampaign> load(AdFormat format, String region, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .addValue("format", format.name())
                .addValue("region", region, Types.VARCHAR)
                .addValue("country", region == null || region.length() < 2 ? null : region.substring(0, 2), Types.VARCHAR);
        return readTx.execute(s -> {
            jdbc.getJdbcOperations().execute("SET LOCAL statement_timeout = " + statementTimeoutMillis);
            Map<UUID, Builder> campaigns = new LinkedHashMap<>();
            jdbc.query(SQL, p, rs -> {
                UUID id = rs.getObject("id", UUID.class);
                Builder b = campaigns.get(id);
                if (b == null) {
                    b = new Builder(rs, id);
                    campaigns.put(id, b);
                }
                b.ads.add(new ServableAd(new AdId(rs.getObject("ad_id", UUID.class)),
                        AdFormat.valueOf(rs.getString("format")), rs.getString("headline"),
                        rs.getString("creative_url"), rs.getString("destination_url")));
            });
            List<ServableCampaign> out = new ArrayList<>(campaigns.size());
            for (Builder b : campaigns.values()) {
                out.add(new ServableCampaign(new CampaignId(b.id), b.bid, b.schedule, b.targeting, b.ads));
            }
            return out;
        });
    }

    private static final class Builder {
        final UUID id;
        final Money bid;
        final CampaignSchedule schedule;
        final TargetingRules targeting;
        final List<ServableAd> ads = new ArrayList<>();

        Builder(ResultSet rs, UUID id) throws SQLException {
            this.id = id;
            this.bid = new Money(rs.getLong("bid_minor"), rs.getString("currency").trim());
            this.schedule = new CampaignSchedule(rs.getObject("start_at", OffsetDateTime.class).toInstant(),
                    rs.getObject("end_at", OffsetDateTime.class).toInstant());
            this.targeting = new TargetingRules(strings(rs, "keywords"), strings(rs, "categories"),
                    strings(rs, "regions"), strings(rs, "audience_segments"));
        }
    }

    private static Set<String> strings(ResultSet rs, String column) throws SQLException {
        Array array = rs.getArray(column);
        if (array == null) {
            return Set.of();
        }
        try {
            return Set.copyOf(Arrays.asList((String[]) array.getArray()));
        } finally {
            array.free();
        }
    }
}
