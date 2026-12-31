package com.adserve.analytics.application;

import com.adserve.analytics.domain.StatsRepository;
import com.adserve.tracking.domain.TrackingEvent;

import java.time.LocalDate;
import java.time.ZoneOffset;

/** UC-11. Idempotent: counters are commutative and each event id is applied once, so order and redelivery do not matter. */
public final class ApplyTrackingEventUseCase {
    private final StatsRepository stats;

    public ApplyTrackingEventUseCase(StatsRepository stats) {
        this.stats = stats;
    }

    /** @return true if the event changed the counters, false if it was a duplicate */
    public boolean apply(TrackingEvent event) {
        LocalDate day = LocalDate.ofInstant(event.occurredAt(), ZoneOffset.UTC);
        long impressions = event.type() == TrackingEvent.Type.IMPRESSION ? 1 : 0;
        long clicks = event.type() == TrackingEvent.Type.CLICK ? 1 : 0;
        return stats.applyOnce(event.eventId(), event.campaignId(), day, impressions, clicks);
    }
}
