package com.adserve.events;

import com.adserve.shared.CampaignId;
import com.adserve.shared.ReservationId;
import com.adserve.tracking.domain.TrackingEvent;
import com.adserve.tracking.domain.TrackingToken;

import java.time.Instant;
import java.util.Objects;

/**
 * One message on topic tracking.v1 (LLD section 7.1). The event id is deterministic ({reservationId}:IMP or
 * {reservationId}:CLK), so every redelivery of the same fact carries the same id and the consumer can drop it.
 */
public record TrackingMessage(String eventId, TrackingEvent.Type type, CampaignId campaignId,
                              ReservationId reservationId, Instant occurredAt) {
    public static final int SCHEMA_VERSION = 1;

    public TrackingMessage {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(campaignId, "campaignId");
        Objects.requireNonNull(reservationId, "reservationId");
        Objects.requireNonNull(occurredAt, "occurredAt");
    }

    public static TrackingMessage impression(TrackingToken token, Instant occurredAt) {
        return new TrackingMessage(token.impressionEventId(), TrackingEvent.Type.IMPRESSION, token.campaignId(),
                token.reservationId(), occurredAt);
    }

    public static TrackingMessage click(ReservationId reservationId, CampaignId campaignId, Instant occurredAt) {
        return new TrackingMessage(reservationId + ":CLK", TrackingEvent.Type.CLICK, campaignId, reservationId,
                occurredAt);
    }

    /** Kafka record key: keeps the impression and the click of one serve on the same partition. */
    public String key() {
        return reservationId.toString();
    }

    public TrackingEvent toEvent() {
        return new TrackingEvent(eventId, type, campaignId, occurredAt);
    }
}
