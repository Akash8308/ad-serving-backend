package com.adserve.tracking.application;

import com.adserve.tracking.domain.AttributionWindowExpired;
import com.adserve.tracking.domain.TrackingEventPublisher;
import com.adserve.tracking.domain.TrackingToken;
import com.adserve.tracking.domain.TrackingTokenCodec;

import java.time.Clock;
import java.time.Instant;

/**
 * UC-09. Verifies the signed token and publishes one impression event (no database state, hence no outbox).
 * The event id is derived from the reservation, so repeated beacons collapse to one counted impression.
 */
public final class RecordImpressionUseCase {
    private final TrackingTokenCodec codec;
    private final TrackingEventPublisher publisher;
    private final Clock clock;

    public RecordImpressionUseCase(TrackingTokenCodec codec, TrackingEventPublisher publisher, Clock clock) {
        this.codec = codec;
        this.publisher = publisher;
        this.clock = clock;
    }

    public ImpressionReceipt record(String signedToken) {
        TrackingToken token = codec.verify(signedToken);
        Instant now = clock.instant();
        if (!now.isBefore(token.expiresAt())) {
            throw new AttributionWindowExpired("the attribution window for this serve has closed");
        }
        publisher.publishImpression(token, now);
        return new ImpressionReceipt(token.impressionEventId());
    }
}
