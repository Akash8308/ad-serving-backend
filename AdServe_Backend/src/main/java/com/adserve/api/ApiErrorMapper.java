package com.adserve.api;

import com.adserve.budget.domain.BudgetBelowCommitted;
import com.adserve.budget.domain.LedgerUnavailable;
import com.adserve.campaign.domain.CampaignNotFound;
import com.adserve.campaign.domain.CampaignNotResumable;
import com.adserve.campaign.domain.ConcurrentModification;
import com.adserve.campaign.domain.InvalidStateTransition;
import com.adserve.serving.domain.CandidateSourceUnavailable;
import com.adserve.shared.DomainRuleViolation;
import com.adserve.shared.ValidationException;
import com.adserve.tracking.domain.AttributionWindowExpired;
import com.adserve.tracking.domain.EventBusUnavailable;
import com.adserve.tracking.domain.InvalidTrackingToken;
import com.adserve.tracking.domain.ServeNotFound;

/** Pure mapping from exceptions to the error catalog; the Spring advice only renders the result. */
public final class ApiErrorMapper {
    private ApiErrorMapper() { }

    public static ApiError map(Throwable t) {
        if (t instanceof ValidationException) {
            return new ApiError(400, "VALIDATION_FAILED", t.getMessage());
        }
        if (t instanceof InvalidTrackingToken) {
            return new ApiError(400, "INVALID_TRACKING_TOKEN", "the tracking token is invalid");
        }
        if (t instanceof UnauthenticatedException) {
            return new ApiError(401, "UNAUTHENTICATED", "authentication is required");
        }
        if (t instanceof ForbiddenException) {
            return new ApiError(403, "FORBIDDEN", t.getMessage());
        }
        if (t instanceof CampaignNotFound) {
            return new ApiError(404, "CAMPAIGN_NOT_FOUND", t.getMessage());
        }
        if (t instanceof ServeNotFound) {
            return new ApiError(404, "SERVE_NOT_FOUND", t.getMessage());
        }
        if (t instanceof InvalidStateTransition) {
            return new ApiError(409, "INVALID_STATE_TRANSITION", t.getMessage());
        }
        if (t instanceof CampaignNotResumable) {
            return new ApiError(409, "CAMPAIGN_NOT_RESUMABLE", t.getMessage());
        }
        if (t instanceof BudgetBelowCommitted) {
            return new ApiError(409, "BUDGET_BELOW_COMMITTED", t.getMessage());
        }
        if (t instanceof ConcurrentModification) {
            return new ApiError(409, "CONCURRENT_MODIFICATION", t.getMessage());
        }
        if (t instanceof AttributionWindowExpired) {
            return new ApiError(410, "ATTRIBUTION_WINDOW_EXPIRED", t.getMessage());
        }
        if (t instanceof EventBusUnavailable) {
            return new ApiError(503, "EVENT_BUS_UNAVAILABLE", "the event bus is unavailable; retry");
        }
        if (t instanceof LedgerUnavailable || t instanceof CandidateSourceUnavailable) {
            return new ApiError(503, "DEPENDENCY_UNAVAILABLE", "a required dependency is unavailable; retry");
        }
        if (t instanceof DomainRuleViolation) {
            return new ApiError(400, "BUSINESS_RULE_VIOLATION", t.getMessage());
        }
        return new ApiError(500, "INTERNAL_ERROR", "an unexpected error occurred");
    }
}
