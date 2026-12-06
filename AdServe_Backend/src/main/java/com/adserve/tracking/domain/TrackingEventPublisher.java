package com.adserve.tracking.domain;

import java.time.Instant;

/** Publishes impression events (Kafka in production). Click events travel through the ledger's outbox instead. */
public interface TrackingEventPublisher {
    /** @throws EventBusUnavailable if the event could not be accepted in time; the client should retry */
    void publishImpression(TrackingToken token, Instant occurredAt);
}
