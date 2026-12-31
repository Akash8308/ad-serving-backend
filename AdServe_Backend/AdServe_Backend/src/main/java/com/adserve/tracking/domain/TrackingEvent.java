package com.adserve.tracking.domain;

import com.adserve.shared.CampaignId;

import java.time.Instant;

/** Fact published for analytics. The deterministic eventId makes redelivery harmless. */
public record TrackingEvent(String eventId, Type type, CampaignId campaignId, Instant occurredAt) {
    public enum Type { IMPRESSION, CLICK }
}
