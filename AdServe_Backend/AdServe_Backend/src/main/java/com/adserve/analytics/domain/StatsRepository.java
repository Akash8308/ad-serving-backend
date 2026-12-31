package com.adserve.analytics.domain;

import com.adserve.shared.CampaignId;

import java.time.LocalDate;
import java.util.List;

public interface StatsRepository {
    /**
     * Records the event exactly once. In PostgreSQL this is one transaction: insert into processed_events, and only if
     * that inserted a row, upsert the daily counters.
     * @return true if applied, false if this eventId was already processed
     */
    boolean applyOnce(String eventId, CampaignId campaignId, LocalDate day, long impressions, long clicks);

    /** Days with data between from and to (both inclusive), oldest first. */
    List<DailyStats> daily(CampaignId campaignId, LocalDate from, LocalDate to);
}
