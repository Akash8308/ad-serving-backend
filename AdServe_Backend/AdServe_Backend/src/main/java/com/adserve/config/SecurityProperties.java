package com.adserve.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.Map;

/**
 * adserve.security.advertiser-auth: "jwt" (production), "dev-token" (development only) or unset (reject every
 * advertiser request).
 * adserve.security.publishers.{publisherId}={apiKey}.
 * adserve.security.jwt.*: issuer, audience, and either hmac-secret (base64, HS256) or jwk-set-uri (RS256/ES256).
 */
@ConfigurationProperties(prefix = "adserve.security")
public record SecurityProperties(String advertiserAuth, Map<String, String> publishers, Jwt jwt) {
    public SecurityProperties {
        publishers = publishers == null ? Map.of() : Map.copyOf(publishers);
        jwt = jwt == null ? new Jwt(null, null, null, null, "advertiserId", Duration.ofSeconds(30)) : jwt;
    }

    public record Jwt(String issuer, String audience, String hmacSecret, String jwkSetUri,
                      @DefaultValue("advertiserId") String advertiserClaim,
                      @DefaultValue("30s") Duration clockSkew) {
    }
}
