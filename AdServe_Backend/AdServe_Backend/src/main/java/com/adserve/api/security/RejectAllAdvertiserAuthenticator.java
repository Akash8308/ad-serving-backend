package com.adserve.api.security;

import com.adserve.api.UnauthenticatedException;
import com.adserve.shared.AdvertiserId;

/** Fail-closed default: until an authentication mode is configured, no advertiser request is accepted. */
public final class RejectAllAdvertiserAuthenticator implements AdvertiserAuthenticator {
    @Override
    public AdvertiserId authenticate(String authorizationHeader) {
        throw new UnauthenticatedException("no advertiser authentication is configured");
    }
}
