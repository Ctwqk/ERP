package com.example.common.security;

import java.time.Instant;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Rejects every access token of a user that was issued before the user's {@code jwt:valid_from:<userId>} timestamp
 * (epoch milliseconds) in Redis. user-service writes that key when an account is disabled or deleted, loses a role or
 * changes its password; all services read it. If Redis cannot be reached the request fails instead of being let in.
 */
public class TokenValidFromValidator implements OAuth2TokenValidator<Jwt> {

    private static final String KEY_PREFIX = "jwt:valid_from:";

    private final StringRedisTemplate redis;

    public TokenValidFromValidator(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public static String key(UUID userId) {
        return KEY_PREFIX + userId;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        UUID userId = JwtUsers.userId(jwt);
        if (userId == null) {
            return OAuth2TokenValidatorResult.success(); // not a user token, so there is no account to revoke
        }
        String validFrom = redis.opsForValue().get(key(userId));
        if (validFrom != null && issuedAtMillis(jwt) < Long.parseLong(validFrom)) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Token has been revoked", null));
        }
        return OAuth2TokenValidatorResult.success();
    }

    /**
     * {@code iat} only has whole seconds, which cannot tell a token issued just before a password change from one
     * issued just after it. Tokens without the millisecond claim count as issued at the start of their second.
     */
    private static long issuedAtMillis(Jwt jwt) {
        if (jwt.getClaims().get(JwtUsers.ISSUED_AT_MILLIS_CLAIM) instanceof Number millis) {
            return millis.longValue();
        }
        Instant issuedAt = jwt.getIssuedAt();
        return issuedAt != null ? issuedAt.toEpochMilli() : Long.MIN_VALUE;
    }
}
