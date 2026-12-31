package com.adserve.campaign.infrastructure;

import com.adserve.campaign.application.CampaignEventPublisher;
import com.adserve.campaign.domain.CampaignEvent;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Hands campaign events to Spring's event bus. Listeners such as the candidate-cache evictor use
 * {@code @TransactionalEventListener(AFTER_COMMIT)}, so they only ever see changes that were committed.
 */
public final class SpringCampaignEventPublisher implements CampaignEventPublisher {
    private final ApplicationEventPublisher publisher;

    public SpringCampaignEventPublisher(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    @Override
    public void publish(CampaignEvent event) {
        publisher.publishEvent(event);
    }
}
