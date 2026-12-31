package com.adserve.api.security;

import com.adserve.api.UnauthenticatedException;
import com.adserve.shared.AdvertiserId;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.function.Consumer;

import static com.adserve.testsupport.TestData.ADVERTISER;
import static com.adserve.testsupport.TestData.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** OPS-05 for the jwt mode. Every key here is generated per run; nothing is a real credential. */
class JwtAdvertiserAuthenticatorTest {
    private static final String ISSUER = "https://issuer.example.test";
    private static final String AUDIENCE = "adserve-api";

    private final byte[] secret = randomBytes(32);
    private final String secretB64 = Base64.getEncoder().encodeToString(secret);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final JwtAdvertiserAuthenticator auth = new JwtAdvertiserAuthenticator(ISSUER, AUDIENCE, secretB64, null,
            "advertiserId", Duration.ofSeconds(30), clock);

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static JWTClaimsSet.Builder validClaims() {
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("user-1")
                .issueTime(Date.from(NOW.minusSeconds(60)))
                .expirationTime(Date.from(NOW.plusSeconds(300)))
                .claim("advertiserId", ADVERTISER.toString());
    }

    private String hs256(JWTClaimsSet claims, byte[] key) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new MACSigner(key));
        return jwt.serialize();
    }

    private String token(Consumer<JWTClaimsSet.Builder> change) throws Exception {
        JWTClaimsSet.Builder b = validClaims();
        change.accept(b);
        return hs256(b.build(), secret);
    }

    private void rejected(String header) {
        assertThrows(UnauthenticatedException.class, () -> auth.authenticate(header));
    }

    @Test
    void aValidTokenYieldsTheAdvertiserClaim() throws Exception {
        assertEquals(ADVERTISER, auth.authenticate("Bearer " + token(b -> { })));
        assertEquals(ADVERTISER, auth.authenticate("bearer " + token(b -> { })), "scheme is case-insensitive");
    }

    @Test
    void missingOrMalformedHeadersAreRejected() {
        rejected(null);
        rejected("");
        rejected("Bearer ");
        rejected("Basic dXNlcjpwYXNz");
        rejected("Bearer not-a-jwt");
        rejected("Bearer " + "a".repeat(9000));
    }

    @Test
    void wrongIssuerAudienceOrSignatureIsRejected() throws Exception {
        rejected("Bearer " + token(b -> b.issuer("https://evil.example.test")));
        rejected("Bearer " + token(b -> b.audience("someone-else")));
        rejected("Bearer " + hs256(validClaims().build(), randomBytes(32)));
    }

    @Test
    void expiryIsCheckedAgainstTheInjectedClockWithSkew() throws Exception {
        rejected("Bearer " + token(b -> b.expirationTime(Date.from(NOW.minusSeconds(31)))));
        assertEquals(ADVERTISER,
                auth.authenticate("Bearer " + token(b -> b.expirationTime(Date.from(NOW.minusSeconds(10))))));
        rejected("Bearer " + token(b -> b.expirationTime(null)));
        rejected("Bearer " + token(b -> b.notBeforeTime(Date.from(NOW.plusSeconds(120)))));
    }

    @Test
    void theAdvertiserClaimMustBePresentAndAUuidString() throws Exception {
        rejected("Bearer " + token(b -> b.claim("advertiserId", null)));
        rejected("Bearer " + token(b -> b.claim("advertiserId", "not-a-uuid")));
        rejected("Bearer " + token(b -> b.claim("advertiserId", 42)));
    }

    @Test
    void unsignedAndUnexpectedAlgorithmsAreRejected() throws Exception {
        rejected("Bearer " + new PlainJWT(validClaims().build()).serialize());
        RSAKey rsa = new RSAKeyGenerator(2048).keyID("k1").generate();
        rejected("Bearer " + rs256(validClaims().build(), rsa));
    }

    @Test
    void configurationIsValidatedAtStartup() {
        assertThrows(IllegalStateException.class, () -> new JwtAdvertiserAuthenticator("", AUDIENCE, secretB64, null,
                "advertiserId", Duration.ofSeconds(30), clock));
        assertThrows(IllegalStateException.class, () -> new JwtAdvertiserAuthenticator(ISSUER, " ", secretB64, null,
                "advertiserId", Duration.ofSeconds(30), clock));
        assertThrows(IllegalStateException.class, () -> new JwtAdvertiserAuthenticator(ISSUER, AUDIENCE, null, null,
                "advertiserId", Duration.ofSeconds(30), clock));
        assertThrows(IllegalStateException.class, () -> new JwtAdvertiserAuthenticator(ISSUER, AUDIENCE, secretB64,
                "https://issuer.example.test/jwks", "advertiserId", Duration.ofSeconds(30), clock));
        String shortSecret = Base64.getEncoder().encodeToString(randomBytes(16));
        assertThrows(IllegalStateException.class, () -> new JwtAdvertiserAuthenticator(ISSUER, AUDIENCE, shortSecret,
                null, "advertiserId", Duration.ofSeconds(30), clock));
    }

    @Test
    void rs256TokensAreVerifiedAgainstTheJwkSet() throws Exception {
        RSAKey rsa = new RSAKeyGenerator(2048).keyID("k1").generate();
        RSAKey other = new RSAKeyGenerator(2048).keyID("k1").generate();
        byte[] jwks = new JWKSet(rsa.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            exchange.getResponseBody().write(jwks);
            exchange.close();
        });
        server.start();
        try {
            String uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
            JwtAdvertiserAuthenticator jwksAuth = new JwtAdvertiserAuthenticator(ISSUER, AUDIENCE, null, uri,
                    "advertiserId", Duration.ofSeconds(30), clock);
            assertEquals(ADVERTISER, jwksAuth.authenticate("Bearer " + rs256(validClaims().build(), rsa)));
            assertThrows(UnauthenticatedException.class,
                    () -> jwksAuth.authenticate("Bearer " + rs256(validClaims().build(), other)));
            assertThrows(UnauthenticatedException.class,
                    () -> jwksAuth.authenticate("Bearer " + hs256(validClaims().build(), secret)));
        } finally {
            server.stop(0);
        }
    }

    private static String rs256(JWTClaimsSet claims, RSAKey key) throws Exception {
        JWSSigner signer = new RSASSASigner(key);
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(signer);
        return jwt.serialize();
    }
}
