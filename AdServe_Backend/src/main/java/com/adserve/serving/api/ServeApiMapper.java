package com.adserve.serving.api;

import com.adserve.api.ForbiddenException;
import com.adserve.api.RequestValues;
import com.adserve.serving.domain.AdRequest;
import com.adserve.serving.domain.ServeOutcome;

import static com.adserve.api.RequestValues.required;

public final class ServeApiMapper {
    private ServeApiMapper() { }

    /**
     * @param authenticatedPublisher the publisher the API key belongs to; the body may only claim that same publisher
     */
    public static AdRequest toAdRequest(String authenticatedPublisher, ServeRequest r) {
        required(r, "request body");
        required(r.publisherId(), "publisherId");
        if (!r.publisherId().equals(authenticatedPublisher)) {
            throw new ForbiddenException("the API key does not belong to publisher " + r.publisherId());
        }
        return new AdRequest(r.publisherId(), r.requestId(), r.pageUrl(), RequestValues.setOf(r.keywords()),
                RequestValues.setOf(r.categories()), r.region(), RequestValues.adFormat(r.adFormat(), "adFormat"),
                RequestValues.setOf(r.audienceSegments()));
    }

    /** FILLED and NO_FILL have different shapes, so they are separate response types. */
    public static Object toResponse(ServeOutcome outcome) {
        return switch (outcome) {
            case ServeOutcome.Filled f -> new FilledResponse(f.requestId(), "FILLED",
                    new ServedAdDto(f.ad().adId().toString(), f.campaignId().toString(), f.ad().headline(),
                            f.ad().creativeUrl(), f.ad().destinationUrl()),
                    new TrackingDto(f.trackingToken(), f.expiresAt()));
            case ServeOutcome.NoFill n -> new NoFillResponse(n.requestId(), "NO_FILL", n.reason().name());
        };
    }
}
