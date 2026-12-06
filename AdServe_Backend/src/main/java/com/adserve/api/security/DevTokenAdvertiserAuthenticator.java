package com.adserve.api.security;

import com.adserve.api.UnauthenticatedException;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.ValidationException;

/**
 * DEVELOPMENT ONLY. "Authorization: Bearer {advertiserId}" - the bearer token IS the advertiser's UUID, so anyone can
 * act as any advertiser. Enabled only by adserve.security.advertiser-auth=dev-token (set in the dev profile).
 * Replace with real JWT verification before any shared deployment.
 */
public final class DevTokenAdvertiserAuthenticator implements AdvertiserAuthenticator {
    private static final String PREFIX = "bearer ";

    @Override
    public AdvertiserId authenticate(String header) {
        if (header == null || header.length() <= PREFIX.length()
                || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            throw new UnauthenticatedException("missing bearer token");
        }
        try {
            return AdvertiserId.of(header.substring(PREFIX.length()).trim());
        } catch (ValidationException e) {
            throw new UnauthenticatedException("invalid bearer token");
        }
    }
}
