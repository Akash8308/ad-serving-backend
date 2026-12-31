package com.adserve.analytics.domain;

import java.time.LocalDate;

public record DailyStats(LocalDate day, long impressions, long clicks) { }
