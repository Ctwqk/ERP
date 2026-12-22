package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.auth.ContainersConfig;
import com.example.common.security.TokenValidFromValidator;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;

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

    @Test
    void revokesTokensIssuedInTheSameMillisecondButNotLaterOnes() {
        for (int i = 0; i < 100; i++) { // in most rounds the revocation gets the same clock reading as the token
            long issuedAt = System.currentTimeMillis();
            service.revokeUserTokens(user);
            assertThat(accepted(issuedAt)).isFalse();
        }
        assertThat(accepted(System.currentTimeMillis() + 1)).isTrue();
    }

    @Test
    void revocationOutlivesTokensIssuedBeforeTheLifetimeWasReduced() {
        Instant expiryOfOldToken = Instant.now().plus(Duration.ofMinutes(60));

        new JwtBlacklistService(redis, 5).revokeUserTokens(user); // restarted with JWT_ACCESS_MINUTES=5

        Duration clockSkew = Duration.ofSeconds(60);
        assertThat(Instant.now().plus(timeToLive())).isAfter(expiryOfOldToken.plus(clockSkew));
    }

    @Test
    void neverShortensTheTimeToLiveButExtendsIt() {
        new JwtBlacklistService(redis, 2880).raiseValidFrom(user, 1_000);
        new JwtBlacklistService(redis, 5).raiseValidFrom(user, 2_000);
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
