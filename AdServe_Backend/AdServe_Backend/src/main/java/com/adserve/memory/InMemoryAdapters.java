package com.adserve.memory;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.analytics.domain.StatsRepository;
import com.adserve.budget.domain.BudgetLedger;
import com.adserve.campaign.domain.CampaignStatus;
import com.adserve.serving.domain.CandidateSource;
import com.adserve.tracking.domain.TrackingEvent;
import com.adserve.tracking.domain.TrackingEventPublisher;

import java.time.Clock;

/**
 * Assembles every port implementation for the "memory" profile and for end-to-end tests. Mirrors the production
 * topology: the ledger's campaign gate reads the campaign store, and a settled click feeds analytics the way the
 * outbox relay and Kafka consumer will.
 */
public final class InMemoryAdapters {
    public final InMemoryCampaignRepository campaigns = new InMemoryCampaignRepository();
    public final StatsRepository stats = new InMemoryStatsRepository();
    public final ApplyTrackingEventUseCase applyTracking = new ApplyTrackingEventUseCase(stats);
    public final BudgetLedger ledger;
    public final CandidateSource candidates;
    public final TrackingEventPublisher events;

    public InMemoryAdapters(Clock clock) {
        this.ledger = new InMemoryBudgetLedger(
                (id, now) -> campaigns.findById(id)
                        .map(c -> c.status() == CampaignStatus.ACTIVE && c.schedule().isActiveAt(now))
                        .orElse(false),
                settled -> applyTracking.apply(new TrackingEvent(settled.id() + ":CLK", TrackingEvent.Type.CLICK,
                        settled.campaignId(), settled.settledAt())));
        this.candidates = new ActiveCampaignCandidateSource(campaigns, clock);
        this.events = new DirectTrackingEventPublisher(applyTracking);
    }
}
