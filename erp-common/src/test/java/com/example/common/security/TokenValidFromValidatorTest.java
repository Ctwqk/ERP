package com.example.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;

class TokenValidFromValidatorTest {

    private static final long REVOKED_AT = 1_790_000_000_500L;

    private final UUID user = UUID.randomUUID();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final TokenValidFromValidator validator = new TokenValidFromValidator(redis);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    private void revokedAt(long millis) {
        when(values.get("jwt:valid_from:" + user)).thenReturn(String.valueOf(millis));
    }

    private Jwt token(Long issuedAtMillis, Instant iat) {
        Jwt.Builder jwt = Jwt.withTokenValue("t").header("alg", "none").claim("uid", user.toString());
        if (issuedAtMillis != null) {
            jwt.claim("iat_ms", issuedAtMillis);
        }
        if (iat != null) {
            jwt.issuedAt(iat);
        }
        return jwt.build();
    }

    private boolean rejected(Jwt jwt) {
        return validator.validate(jwt).hasErrors();
    }

    @Test
    void acceptsTokensOfUsersWithoutRevocation() {
        assertThat(rejected(token(REVOKED_AT, null))).isFalse();
    }

    @Test
    void separatesTokensIssuedWithinTheSameSecond() {
        revokedAt(REVOKED_AT);
        Instant sameSecond = Instant.ofEpochMilli(REVOKED_AT).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

        assertThat(rejected(token(REVOKED_AT - 1, sameSecond))).isTrue();
        assertThat(rejected(token(REVOKED_AT + 1, sameSecond))).isFalse();
        assertThat(validator.validate(token(REVOKED_AT - 1, sameSecond)).getErrors())
                .extracting(OAuth2Error::getErrorCode).containsExactly("invalid_token");
    }

    @Test
    void fallsBackToIssuedAtSecondsAndRejectsTokensWithoutAnyIssueTime() {
        revokedAt(REVOKED_AT);

        assertThat(rejected(token(null, Instant.ofEpochMilli(REVOKED_AT - 500)))).isTrue();
        assertThat(rejected(token(null, Instant.ofEpochMilli(REVOKED_AT + 500)))).isFalse();
        assertThat(rejected(token(null, null))).isTrue();
    }

    @Test
    void doesNotLetTokensThroughWhenRedisIsDown() {
        when(values.get("jwt:valid_from:" + user)).thenThrow(new RedisConnectionFailureException("down"));

        assertThatThrownBy(() -> validator.validate(token(REVOKED_AT, null)))
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    /** item, inventory, task and notification service use exactly this auto-configured decoder. */
    @Test
    void isPartOfTheDecoderThatSpringBootConfiguresForResourceServers() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("k").generate();
        byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            exchange.getResponseBody().write(jwks);
            exchange.close();
        });
        server.start();
        try {
            long issuedAt = Instant.now().toEpochMilli();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k").build(),
                    new JWTClaimsSet.Builder().issuer("http://issuer").subject("u@example.com")
                            .claim("uid", user.toString()).claim("iat_ms", issuedAt)
                            .issueTime(new Date(issuedAt)).expirationTime(new Date(issuedAt + 60_000)).build());
            jwt.sign(new RSASSASigner(key));
            String token = jwt.serialize();

            new WebApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(ErpSecurityAutoConfiguration.class,
                            SecurityAutoConfiguration.class, OAuth2ResourceServerAutoConfiguration.class,
                            WebMvcAutoConfiguration.class))
                    .withBean(StringRedisTemplate.class, () -> redis)
                    .withPropertyValues(
                            "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://"
                                    + server.getAddress().getAddress().getHostAddress() + ":"
                                    + server.getAddress().getPort() + "/jwks",
                            "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://issuer")
                    .run(context -> {
                        JwtDecoder decoder = context.getBean(JwtDecoder.class);
                        assertThat(decoder.decode(token).getSubject()).isEqualTo("u@example.com");

                        revokedAt(issuedAt + 1);
                        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtValidationException.class)
                                .hasMessageContaining("Token has been revoked");
                    });
        } finally {
            server.stop(0);
        }
    }
}
