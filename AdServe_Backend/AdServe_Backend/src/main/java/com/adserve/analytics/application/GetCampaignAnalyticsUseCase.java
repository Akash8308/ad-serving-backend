package com.adserve.analytics.application;

import com.adserve.analytics.domain.CampaignAnalytics;
import com.adserve.analytics.domain.DailyStats;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignNotFound;
import com.adserve.campaign.domain.CampaignRepository;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.Money;
import com.adserve.shared.ValidationException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** UC-12. Counts come from the event pipeline (eventually consistent); spend comes from the ledger (exact). */
public final class GetCampaignAnalyticsUseCase {
    private static final long MAX_RANGE_DAYS = 365;

    private final CampaignRepository campaigns;
    private final BudgetLedger ledger;
    private final StatsRepository stats;
    private final Clock clock;

    public GetCampaignAnalyticsUseCase(CampaignRepository campaigns, BudgetLedger ledger, StatsRepository stats, Clock clock) {
        this.campaigns = campaigns;
        this.ledger = ledger;
        this.stats = stats;
        this.clock = clock;
    }

    /** @param from inclusive, defaults to six days before {@code to}; @param to inclusive, defaults to today (UTC) */
    public CampaignAnalytics get(AdvertiserId requester, CampaignId id, LocalDate from, LocalDate to) {
        Instant now = clock.instant();
        LocalDate end = to != null ? to : LocalDate.ofInstant(now, ZoneOffset.UTC);
        LocalDate start = from != null ? from : end.minusDays(6);
        if (start.isAfter(end)) {
            throw new ValidationException("'from' must not be after 'to'");
        }
        if (ChronoUnit.DAYS.between(start, end) > MAX_RANGE_DAYS) {
            throw new ValidationException("the date range may not exceed " + (MAX_RANGE_DAYS + 1) + " days");
        }
        Campaign campaign = campaigns.findById(id).orElseThrow(() -> new CampaignNotFound("campaign not found: " + id));
        campaign.assertOwnedBy(requester);

        List<DailyStats> daily = stats.daily(id, start, end);
        long impressions = daily.stream().mapToLong(DailyStats::impressions).sum();
        long clicks = daily.stream().mapToLong(DailyStats::clicks).sum();
        Money spent = ledger.snapshot(id, now).totalSpent();
        return new CampaignAnalytics(id, start, end, impressions, clicks, spent, daily);
    }
}
