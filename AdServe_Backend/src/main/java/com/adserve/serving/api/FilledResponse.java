package com.adserve.serving.api;

public record FilledResponse(String requestId, String status, ServedAdDto ad, TrackingDto tracking) { }
