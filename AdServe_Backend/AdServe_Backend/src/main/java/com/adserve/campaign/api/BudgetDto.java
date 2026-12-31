package com.adserve.campaign.api;

public record BudgetDto(long totalLimitMinor, long totalSpentMinor, long totalReservedMinor, long remainingTotalMinor,
                        long dailyLimitMinor, long dailySpentMinor, long dailyReservedMinor, long remainingTodayMinor) { }
