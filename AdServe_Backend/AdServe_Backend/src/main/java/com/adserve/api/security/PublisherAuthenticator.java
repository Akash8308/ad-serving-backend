package com.adserve.api.security;

public interface PublisherAuthenticator {
    /** @return the publisher id the API key belongs to
     *  @throws com.adserve.api.UnauthenticatedException when the key is missing or unknown */
    String authenticate(String apiKeyHeader);
}
