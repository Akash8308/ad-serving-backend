package com.adserve.memory;

import com.adserve.analytics.domain.DailyStats;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.shared.CampaignId;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class InMemoryStatsRepository implements StatsRepository {
    private final Set<String> processed = new HashSet<>();
    private final Map<CampaignId, TreeMap<LocalDate, long[]>> counters = new HashMap<>();

    @Override
    public synchronized boolean applyOnce(String eventId, CampaignId campaignId, LocalDate day, long impressions, long clicks) {
        if (!processed.add(eventId)) {
            return false;
        }
        long[] cell = counters.computeIfAbsent(campaignId, k -> new TreeMap<>()).computeIfAbsent(day, k -> new long[2]);
        cell[0] += impressions;
        cell[1] += clicks;
        return true;
    }

    @Override
    public synchronized List<DailyStats> daily(CampaignId campaignId, LocalDate from, LocalDate to) {
        List<DailyStats> out = new ArrayList<>();
        TreeMap<LocalDate, long[]> days = counters.get(campaignId);
        if (days != null) {
            for (Map.Entry<LocalDate, long[]> e : days.subMap(from, true, to, true).entrySet()) {
                out.add(new DailyStats(e.getKey(), e.getValue()[0], e.getValue()[1]));
            }
        }
        return out;
    }
}
