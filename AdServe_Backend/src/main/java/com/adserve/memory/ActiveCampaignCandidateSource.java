package com.adserve.memory;

import com.adserve.campaign.domain.Campaign;
import com.adserve.campaign.domain.CampaignStatus;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.serving.domain.ServableAd;
import com.adserve.serving.domain.ServableCampaign;
import com.adserve.shared.AdFormat;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Builds the serving read model straight from the in-memory campaigns (no cache layer in memory mode). */
public final class ActiveCampaignCandidateSource implements CandidateSource {
    private final InMemoryCampaignRepository campaigns;
    private final Clock clock;

    public ActiveCampaignCandidateSource(InMemoryCampaignRepository campaigns, Clock clock) {
        this.campaigns = campaigns;
        this.clock = clock;
    }

    @Override
    public List<ServableCampaign> candidates(AdFormat format, String region) {
        Instant now = clock.instant();
        List<ServableCampaign> out = new ArrayList<>();
        for (Campaign c : campaigns.findAll()) {
            if (c.status() != CampaignStatus.ACTIVE || c.schedule().hasEndedAt(now) || !c.targeting().matchesRegion(region)) {
                continue;
            }
            List<ServableAd> ads = c.ads().stream()
                    .filter(ad -> ad.format() == format)
                    .map(ad -> new ServableAd(ad.id(), ad.format(), ad.headline(), ad.creativeUrl(), ad.destinationUrl()))
                    .toList();
            if (!ads.isEmpty()) {
                out.add(new ServableCampaign(c.id(), c.bid(), c.schedule(), c.targeting(), ads));
            }
        }
        return out;
    }
}
