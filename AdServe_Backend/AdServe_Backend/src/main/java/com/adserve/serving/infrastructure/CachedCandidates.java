package com.adserve.serving.infrastructure;

import com.adserve.serving.domain.ServableAd;
import com.adserve.serving.domain.ServableCampaign;
import com.adserve.shared.AdFormat;
import com.adserve.shared.AdId;
import com.adserve.shared.CampaignId;
import com.adserve.shared.CampaignSchedule;
import com.adserve.shared.Money;
import com.adserve.shared.TargetingRules;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;

/**
 * JSON value stored under a candidate-cache key (LLD section 6.2). Plain strings and numbers only, so the format
 * does not depend on ObjectMapper settings. A value with any other schemaVersion is treated as a miss (CCH-03).
 */
public record CachedCandidates(int schemaVersion, List<CachedCampaign> campaigns) {
    public static final int SCHEMA_VERSION = 1;

    public record CachedCampaign(String id, long bidMinor, String currency, String startAt, String endAt,
                                 List<String> keywords, List<String> categories, List<String> regions,
                                 List<String> audienceSegments, List<CachedAd> ads) { }

    public record CachedAd(String id, String format, String headline, String creativeUrl, String destinationUrl) { }

    public static CachedCandidates of(List<ServableCampaign> campaigns) {
        return new CachedCandidates(SCHEMA_VERSION, campaigns.stream().map(c -> new CachedCampaign(
                c.id().toString(), c.bid().minor(), c.bid().currency(),
                c.schedule().startAt().toString(), c.schedule().endAt().toString(),
                List.copyOf(c.targeting().keywords()), List.copyOf(c.targeting().categories()),
                List.copyOf(c.targeting().regions()), List.copyOf(c.targeting().audienceSegments()),
                c.ads().stream().map(a -> new CachedAd(a.id().toString(), a.format().name(), a.headline(),
                        a.creativeUrl(), a.destinationUrl())).toList())).toList());
    }

    public List<ServableCampaign> toCampaigns() {
        return campaigns.stream().map(c -> new ServableCampaign(
                CampaignId.of(c.id()),
                new Money(c.bidMinor(), c.currency()),
                new CampaignSchedule(Instant.parse(c.startAt()), Instant.parse(c.endAt())),
                new TargetingRules(set(c.keywords()), set(c.categories()), set(c.regions()), set(c.audienceSegments())),
                c.ads().stream().map(a -> new ServableAd(AdId.of(a.id()), AdFormat.valueOf(a.format()), a.headline(),
                        a.creativeUrl(), a.destinationUrl())).toList())).toList();
    }

    private static HashSet<String> set(List<String> values) {
        return values == null ? new HashSet<>() : new HashSet<>(values);
    }
}
