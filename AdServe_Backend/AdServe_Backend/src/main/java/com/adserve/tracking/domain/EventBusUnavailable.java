package com.adserve.tracking.domain;

import com.adserve.shared.DomainRuleViolation;

public final class EventBusUnavailable extends DomainRuleViolation {
    public EventBusUnavailable(String message) {
        super(message);
    }
}
