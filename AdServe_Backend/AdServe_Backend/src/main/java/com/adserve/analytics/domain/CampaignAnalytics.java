package com.adserve.analytics.domain;

import com.adserve.shared.CampaignId;
import com.adserve.shared.Money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

public record CampaignAnalytics(CampaignId campaignId, LocalDate from, LocalDate to, long impressions, long clicks,
                                Money totalSpent, List<DailyStats> daily) {
    public CampaignAnalytics {
        daily = List.copyOf(daily);
    }

    /**
     * clicks / impressions to 4 decimal places (half-even); 0 when there are no impressions. Can exceed 1 if impression
     * beacons were lost; it is reported as is rather than clamped.
     */
    public BigDecimal ctr() {
        if (impressions == 0) {
            return BigDecimal.ZERO.setScale(4);
        }
        return BigDecimal.valueOf(clicks).divide(BigDecimal.valueOf(impressions), 4, RoundingMode.HALF_EVEN);
    }
}
