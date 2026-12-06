package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * adserve.security.advertiser-auth: "dev-token" (development only) or unset (reject every advertiser request).
 * adserve.security.publishers.{publisherId}={apiKey}.
 */
@ConfigurationProperties(prefix = "adserve.security")
public record SecurityProperties(String advertiserAuth, Map<String, String> publishers) {
    public SecurityProperties {
        publishers = publishers == null ? Map.of() : Map.copyOf(publishers);
    }
}
