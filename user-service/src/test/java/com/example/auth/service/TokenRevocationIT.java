package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.auth.ContainersConfig;
import com.example.auth.security.JwksProvider;
import com.example.auth.security.JwtIssuer;
import com.example.common.security.TokenValidFromValidator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/** The {@code jwt:valid_from:<userId>} entry in a real Redis. Same configuration as AuthFlowIT to share its context. */
@SpringBootTest(properties = {
        "erp.bootstrap.admin.email=admin@erp.test",
        "erp.bootstrap.admin.password=admin-test-password"
})
@AutoConfigureMockMvc
@Import(ContainersConfig.class)
class TokenRevocationIT {

    @Autowired StringRedisTemplate redis;
    @Autowired JwtBlacklistService service;
    @Autowired TokenValidFromValidator validator;
    @Autowired JwtDecoder decoder;
    @Autowired JwksProvider keys;
    @Autowired JwtIssuer systemIssuer;

    private final UUID user = UUID.randomUUID();
    private final String key = "jwt:valid_from:" + user;

    private boolean accepted(long issuedAtMillis) {
        return !validator.validate(Jwt.withTokenValue("t").header("alg", "none").claim("uid", user.toString())
                .claim("iat_ms", issuedAtMillis).build()).hasErrors();
    }

    private Duration timeToLive() {
        return Duration.ofMillis(redis.getExpire(key, TimeUnit.MILLISECONDS));
    }

    @Test
    void lateArrivalOfAnOlderRevocationDoesNotMoveTheTimestampBack() {
        service.raiseValidFrom(user, 2_000);
        service.raiseValidFrom(user, 1_000);
        assertThat(redis.opsForValue().get(key)).isEqualTo("2000");
        assertThat(accepted(1_999)).isFalse();

        service.raiseValidFrom(user, 2_001);
        assertThat(redis.opsForValue().get(key)).isEqualTo("2001");
    }

    @Test
    void latestOfManyConcurrentRevocationsWins() {
        long base = System.currentTimeMillis();
        IntStream.rangeClosed(1, 200).parallel().forEach(i -> service.raiseValidFrom(user, base + i));

        assertThat(redis.opsForValue().get(key)).isEqualTo(String.valueOf(base + 200));
    }

    /** Token and revocation from the same stopped clock, checked by the decoder that user-service really uses. */
    @Test
    void revokesTokensIssuedInTheSameMillisecondButNotInTheNextOne() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        Clock clock = mock(Clock.class, CALLS_REAL_METHODS); // millis() is derived from instant()
        when(clock.instant()).thenAnswer(inv -> now.get());
        JwtIssuer issuer = new JwtIssuer(keys, systemIssuer.issuer(), 60, clock);
        JwtBlacklistService revocations = new JwtBlacklistService(redis, 60, clock);

        String before = issuer.issueToken(user, "u@erp.test", List.of());
        assertThat(decoder.decode(before).getSubject()).isEqualTo("u@erp.test");
        revocations.revokeUserTokens(user);
        String sameMillisecond = issuer.issueToken(user, "u@erp.test", List.of());
        now.updateAndGet(t -> t.plusMillis(1));
        String nextMillisecond = issuer.issueToken(user, "u@erp.test", List.of());

        assertThatThrownBy(() -> decoder.decode(before)).hasMessageContaining("revoked");
        assertThatThrownBy(() -> decoder.decode(sameMillisecond)).hasMessageContaining("revoked");
        assertThat(decoder.decode(nextMillisecond).getSubject()).isEqualTo("u@erp.test");
    }

    @Test
    void revocationOutlivesTokensIssuedBeforeTheLifetimeWasReduced() {
        Instant expiryOfOldToken = Instant.now().plus(Duration.ofMinutes(60));

        new JwtBlacklistService(redis, 5, Clock.systemUTC()).revokeUserTokens(user); // restarted with JWT_ACCESS_MINUTES=5

        Duration clockSkew = Duration.ofSeconds(60);
        assertThat(Instant.now().plus(timeToLive())).isAfter(expiryOfOldToken.plus(clockSkew));
    }

    @Test
    void neverShortensTheTimeToLiveButExtendsIt() {
        new JwtBlacklistService(redis, 2880, Clock.systemUTC()).raiseValidFrom(user, 1_000);
        new JwtBlacklistService(redis, 5, Clock.systemUTC()).raiseValidFrom(user, 2_000);
        assertThat(redis.opsForValue().get(key)).isEqualTo("2000");
        assertThat(timeToLive()).isGreaterThan(Duration.ofMinutes(2880));

        redis.expire(key, Duration.ofMinutes(1));
        service.raiseValidFrom(user, 1_500); // older, but its tokens have to stay revoked just as long
        assertThat(redis.opsForValue().get(key)).isEqualTo("2000");
        assertThat(timeToLive()).isGreaterThan(Duration.ofHours(24));

        redis.persist(key);
        service.raiseValidFrom(user, 3_000);
        assertThat(redis.opsForValue().get(key)).isEqualTo("3000");
        assertThat(redis.getExpire(key)).isEqualTo(-1);
    }
}
