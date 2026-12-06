package com.adserve.config;

import com.adserve.campaign.application.CampaignEventPublisher;
import com.adserve.campaign.domain.CampaignEvent;

import java.util.logging.Logger;

/** Placeholder until the Redis candidate cache exists; then this becomes the after-commit cache eviction. */
public final class LoggingCampaignEventPublisher implements CampaignEventPublisher {
    private static final Logger LOG = Logger.getLogger(LoggingCampaignEventPublisher.class.getName());

    @Override
    public void publish(CampaignEvent event) {
        LOG.fine(() -> "campaign event: " + event);
    }
}
