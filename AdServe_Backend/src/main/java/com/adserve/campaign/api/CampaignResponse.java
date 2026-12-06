package com.adserve.campaign.api;

import java.time.Instant;
import java.util.List;

public record CampaignResponse(String id, String name, String status, String servingState, long bidMinor, String currency,
                               Instant startAt, Instant endAt, TargetingDto targeting, List<AdDto> ads, BudgetDto budget,
                               long version) { }
