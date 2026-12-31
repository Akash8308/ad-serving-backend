package com.adserve.analytics.api;

import java.math.BigDecimal;
import java.util.List;

public record AnalyticsResponse(String campaignId, String from, String to, long impressions, long clicks,
                                BigDecimal ctr, long spentMinor, List<Day> daily) {
    public record Day(String day, long impressions, long clicks) { }
}
