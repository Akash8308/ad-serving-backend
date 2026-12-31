package com.adserve.api.security;

import com.adserve.api.UnauthenticatedException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** Publisher API keys from configuration (publisherId -> key), compared in constant time. Empty config rejects all. */
public final class ConfiguredPublisherAuthenticator implements PublisherAuthenticator {
    private final Map<String, String> keysByPublisher;

    public ConfiguredPublisherAuthenticator(Map<String, String> keysByPublisher) {
        this.keysByPublisher = Map.copyOf(keysByPublisher);
    }

    @Override
    public String authenticate(String apiKeyHeader) {
        if (apiKeyHeader == null || apiKeyHeader.isBlank()) {
            throw new UnauthenticatedException("missing publisher API key");
        }
        byte[] presented = apiKeyHeader.getBytes(StandardCharsets.UTF_8);
        String match = null;
        for (Map.Entry<String, String> entry : keysByPublisher.entrySet()) {
            if (MessageDigest.isEqual(entry.getValue().getBytes(StandardCharsets.UTF_8), presented)) {
                match = entry.getKey();
            }
        }
        if (match == null) {
            throw new UnauthenticatedException("unknown publisher API key");
        }
        return match;
    }
}
