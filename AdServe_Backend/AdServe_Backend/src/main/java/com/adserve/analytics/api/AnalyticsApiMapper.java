package com.adserve.analytics.api;

import com.adserve.analytics.domain.CampaignAnalytics;

public final class AnalyticsApiMapper {
    private AnalyticsApiMapper() { }

    public static AnalyticsResponse toResponse(CampaignAnalytics a) {
        return new AnalyticsResponse(a.campaignId().toString(), a.from().toString(), a.to().toString(),
                a.impressions(), a.clicks(), a.ctr(), a.totalSpent().minor(),
                a.daily().stream().map(d -> new AnalyticsResponse.Day(d.day().toString(), d.impressions(), d.clicks())).toList());
    }
}
