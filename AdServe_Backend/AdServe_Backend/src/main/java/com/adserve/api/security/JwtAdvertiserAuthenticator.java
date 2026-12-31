package com.adserve.api.security;

import com.adserve.api.UnauthenticatedException;
import com.adserve.shared.AdvertiserId;
import com.adserve.shared.ValidationException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

import java.net.MalformedURLException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.Set;

/**
 * Production advertiser authentication (LLD section 8): {@code Authorization: Bearer <JWT>} verified with HS256 and a
 * shared secret, or RS256/ES256 against a JWKS endpoint. Requires {@code exp}, an exact {@code iss}, an {@code aud}
 * containing the configured audience, and an advertiser-id claim holding a UUID. Every failure is a 401 with a
 * generic message, so callers learn nothing about which check failed.
 */
public final class JwtAdvertiserAuthenticator implements AdvertiserAuthenticator {
    private static final String PREFIX = "bearer ";
    private static final int MAX_TOKEN_LENGTH = 8 * 1024;
    private static final int MIN_HMAC_SECRET_BYTES = 32;

    private final DefaultJWTProcessor<SecurityContext> processor;
    private final String advertiserClaim;

    public JwtAdvertiserAuthenticator(String issuer, String audience, String hmacSecret, String jwkSetUri,
                                      String advertiserClaim, Duration clockSkew, Clock clock) {
        if (isBlank(issuer) || isBlank(audience)) {
            throw new IllegalStateException("adserve.security.jwt.issuer and .audience are required for jwt auth");
        }
        if (isBlank(hmacSecret) == isBlank(jwkSetUri)) {
            throw new IllegalStateException(
                    "set exactly one of adserve.security.jwt.hmac-secret or adserve.security.jwt.jwk-set-uri");
        }
        this.advertiserClaim = isBlank(advertiserClaim) ? "advertiserId" : advertiserClaim;

        processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(isBlank(hmacSecret)
                ? new JWSVerificationKeySelector<>(Set.of(JWSAlgorithm.RS256, JWSAlgorithm.ES256), jwks(jwkSetUri))
                : new JWSVerificationKeySelector<>(JWSAlgorithm.HS256, new ImmutableSecret<>(secret(hmacSecret))));

        DefaultJWTClaimsVerifier<SecurityContext> verifier = new DefaultJWTClaimsVerifier<>(
                Set.of(audience),
                new JWTClaimsSet.Builder().issuer(issuer).build(),
                Set.of("exp", "iss", "aud", this.advertiserClaim),
                Set.of()) {
            @Override
            protected Date currentTime() {
                return Date.from(clock.instant());
            }
        };
        verifier.setMaxClockSkew((int) Math.min(Integer.MAX_VALUE, clockSkew == null ? 30 : clockSkew.toSeconds()));
        processor.setJWTClaimsSetVerifier(verifier);
    }

    @Override
    public AdvertiserId authenticate(String header) {
        if (header == null || header.length() <= PREFIX.length()
                || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            throw new UnauthenticatedException("missing bearer token");
        }
        String token = header.substring(PREFIX.length()).trim();
        if (token.isEmpty() || token.length() > MAX_TOKEN_LENGTH) {
            throw new UnauthenticatedException("invalid bearer token");
        }
        JWTClaimsSet claims;
        try {
            claims = processor.process(token, null);
        } catch (Exception e) { // ParseException, BadJOSEException, JOSEException and parser runtime errors
            throw new UnauthenticatedException("invalid bearer token");
        }
        if (!(claims.getClaim(advertiserClaim) instanceof String advertiser)) {
            throw new UnauthenticatedException("invalid bearer token");
        }
        try {
            return AdvertiserId.of(advertiser);
        } catch (ValidationException e) {
            throw new UnauthenticatedException("invalid bearer token");
        }
    }

    private static byte[] secret(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("adserve.security.jwt.hmac-secret must be base64", e);
        }
        if (bytes.length < MIN_HMAC_SECRET_BYTES) {
            throw new IllegalStateException("adserve.security.jwt.hmac-secret must decode to at least "
                    + MIN_HMAC_SECRET_BYTES + " bytes");
        }
        return bytes;
    }

    private static JWKSource<SecurityContext> jwks(String uri) {
        try {
            return JWKSourceBuilder.<SecurityContext>create(URI.create(uri.trim()).toURL()).retrying(true).build();
        } catch (MalformedURLException | IllegalArgumentException e) {
            throw new IllegalStateException("adserve.security.jwt.jwk-set-uri is not a valid URL", e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
