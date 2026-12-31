package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/** adserve.tracking.signing-key-id and adserve.tracking.keys.{id}=base64 key (at least 32 bytes decoded). */
@ConfigurationProperties(prefix = "adserve.tracking")
public record TrackingProperties(String signingKeyId, Map<String, String> keys) {
    public TrackingProperties {
        keys = keys == null ? Map.of() : Map.copyOf(keys);
    }
}
