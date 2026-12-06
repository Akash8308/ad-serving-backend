package com.adserve.tracking.application;

public enum ClickOutcome {
    /** First valid click: the reserved amount was charged. */
    SETTLED,
    /** The same serve was already charged; nothing changed. */
    DUPLICATE
}
