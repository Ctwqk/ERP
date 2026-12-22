package com.example.auth.component;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.auth.service.JwtBlacklistService;
import com.example.common.security.TokenValidFromValidator;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.Jwt;

class BlacklistJwtValidatorTest {

    private final UUID user = UUID.randomUUID();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final BlacklistJwtValidator validator = new BlacklistJwtValidator(new JwtBlacklistService(redis, 60, Clock.systemUTC()),
            new TokenValidFromValidator(redis));
    private final Jwt token = Jwt.withTokenValue("t").header("alg", "none").jti("id-1")
            .claim("uid", user.toString()).claim("iat_ms", 1000L).build();

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    private void assertRevoked() {
        assertThat(validator.validate(token).getErrors()).extracting(OAuth2Error::getErrorCode)
                .containsExactly("invalid_token");
    }

    @Test
    void acceptsTokenThatWasNotRevoked() {
        when(values.get("jwt:valid_from:" + user)).thenReturn("1000");

        assertThat(validator.validate(token).hasErrors()).isFalse();
    }

    @Test
    void rejectsLoggedOutToken() {
        when(redis.hasKey("jwt:bl:id-1")).thenReturn(true);

        assertRevoked();
    }

    @Test
    void rejectsTokenIssuedBeforeTheUsersValidFrom() {
        when(values.get("jwt:valid_from:" + user)).thenReturn("1001");

        assertRevoked();
    }
}
