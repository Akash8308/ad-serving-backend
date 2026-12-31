package com.adserve.testsupport;

import com.adserve.shared.AdFormat;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** Direct SQL fixtures for tests that need rows the ledger's foreign keys and gate depend on. */
public final class PgFixtures {
    private PgFixtures() { }

    /** An ACTIVE campaign row running from a year before {@link TestData#NOW} to a year after. */
    public static void insertActiveCampaign(NamedParameterJdbcTemplate jdbc, CampaignId id, long bidMinor) {
        OffsetDateTime now = OffsetDateTime.ofInstant(TestData.NOW, ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO campaigns (id, advertiser_id, name, status, bid_minor, currency, start_at, end_at,
                                       keywords, categories, regions, audience_segments, version, created_at, updated_at)
                VALUES (:id, :adv, 'fixture', 'ACTIVE', :bid, 'INR', :start, :end,
                        '{shoes}', '{}', '{}', '{}', 0, :now, :now)
                """, new MapSqlParameterSource()
                .addValue("id", id.value())
                .addValue("adv", UUID.fromString("00000000-0000-0000-0000-0000000000a1"))
                .addValue("bid", bidMinor)
                .addValue("start", now.minus(Duration.ofDays(365)))
                .addValue("end", now.plus(Duration.ofDays(365)))
                .addValue("now", now));
    }

    public static void setStatus(NamedParameterJdbcTemplate jdbc, CampaignId id, String status) {
        jdbc.update("UPDATE campaigns SET status = :s WHERE id = :id",
                new MapSqlParameterSource("s", status).addValue("id", id.value()));
    }

    public static AdId insertAd(NamedParameterJdbcTemplate jdbc, CampaignId campaignId, AdFormat format) {
        AdId id = AdId.newId();
        jdbc.update("""
                INSERT INTO ads (id, campaign_id, format, headline, creative_url, destination_url)
                VALUES (:id, :cid, :format, 'Headline', 'https://cdn.example.com/a.png', 'https://example.com/a')
                """, new MapSqlParameterSource("id", id.value())
                .addValue("cid", campaignId.value())
                .addValue("format", format.name()));
        return id;
    }

    /** Sets a campaign's targeted regions (empty = everywhere). */
    public static void setRegions(NamedParameterJdbcTemplate jdbc, CampaignId id, String... regions) {
        jdbc.getJdbcTemplate().update(con -> {
            var ps = con.prepareStatement("UPDATE campaigns SET regions = ? WHERE id = ?");
            ps.setArray(1, con.createArrayOf("text", regions));
            ps.setObject(2, id.value());
            return ps;
        });
    }

    public static void setEndAt(NamedParameterJdbcTemplate jdbc, CampaignId id, OffsetDateTime endAt) {
        jdbc.update("UPDATE campaigns SET end_at = :e, start_at = :e - interval '30 days' WHERE id = :id",
                new MapSqlParameterSource("e", endAt).addValue("id", id.value()));
    }
}
