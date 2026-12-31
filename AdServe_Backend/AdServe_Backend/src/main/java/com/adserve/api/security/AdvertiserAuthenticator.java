package com.adserve.api.security;

import com.adserve.shared.AdvertiserId;

public interface AdvertiserAuthenticator {
    /** @throws com.adserve.api.UnauthenticatedException when the credentials are missing or invalid */
    AdvertiserId authenticate(String authorizationHeader);
}
