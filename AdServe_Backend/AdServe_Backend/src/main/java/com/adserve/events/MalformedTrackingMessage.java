package com.adserve.events;

/** A tracking.v1 record that can never be processed: retrying cannot help, so it goes straight to the DLT. */
public final class MalformedTrackingMessage extends RuntimeException {
    public MalformedTrackingMessage(String message) {
        super(message);
    }

    public MalformedTrackingMessage(String message, Throwable cause) {
        super(message, cause);
    }
}
