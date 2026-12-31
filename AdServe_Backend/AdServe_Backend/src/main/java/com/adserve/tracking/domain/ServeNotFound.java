package com.adserve.tracking.domain;

import com.adserve.shared.DomainRuleViolation;

public final class ServeNotFound extends DomainRuleViolation {
    public ServeNotFound(String message) {
        super(message);
    }
}
