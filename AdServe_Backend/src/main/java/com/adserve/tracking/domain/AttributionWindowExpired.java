package com.adserve.tracking.domain;

import com.adserve.shared.DomainRuleViolation;

public final class AttributionWindowExpired extends DomainRuleViolation {
    public AttributionWindowExpired(String message) {
        super(message);
    }
}
