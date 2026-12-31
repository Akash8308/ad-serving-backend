package com.adserve.campaign.api;

import java.time.Instant;
import java.util.List;

/**
 * Body for POST (create) and PUT (full update). On update both budget fields may be omitted to leave the budget
 * unchanged; supplying only one of them is rejected.
 */
public record CampaignRequest(String name, Long bidMinor, String currency, Long totalBudgetMinor, Long dailyBudgetMinor,
                              Instant startAt, Instant endAt, TargetingDto targeting, List<AdDto> ads) { }
