package com.adserve.serving.api;

import java.time.Instant;

public record TrackingDto(String token, Instant expiresAt) { }
