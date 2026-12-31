package com.adserve.memory;

import com.adserve.analytics.application.ApplyTrackingEventUseCase;
import com.adserve.tracking.domain.TrackingEvent;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingToken;

import java.time.Instant;

/** Stand-in for Kafka: hands the event straight to the analytics use case in the same JVM. */
public final class DirectTrackingEventPublisher implements TrackingEventPublisher {
    private final ApplyTrackingEventUseCase analytics;

    public DirectTrackingEventPublisher(ApplyTrackingEventUseCase analytics) {
        this.analytics = analytics;
    }

    @Override
    public void publishImpression(TrackingToken token, Instant occurredAt) {
        analytics.apply(new TrackingEvent(token.impressionEventId(), TrackingEvent.Type.IMPRESSION,
                token.campaignId(), occurredAt));
    }
}
