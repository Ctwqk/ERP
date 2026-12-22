package com.example.auth.service;

import com.example.common.security.TokenValidFromValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class JwtBlacklistService {
    private static final String BLACKLIST_PREFIX = "jwt:bl:";

    /** Resource servers accept a token for up to 60 s after it expired (clock skew), so entries outlive that. */
    private static final Duration EXPIRY_MARGIN = Duration.ofMinutes(2);

    /**
     * Revocations are kept at least this long, even if tokens are now issued for a shorter time: after
     * security.jwt.access-minutes was reduced, tokens with the previous lifetime are still around.
     */
    private static final Duration MIN_VALID_FROM_TTL = Duration.ofHours(24);

    /** Never moves the timestamp back and never shortens the time to live, whatever order writes arrive in. */
    private static final RedisScript<Long> RAISE_VALID_FROM = RedisScript.of("""
            local ttl = redis.call('PTTL', KEYS[1])
            local current = tonumber(redis.call('GET', KEYS[1]) or '')
            if not current or tonumber(ARGV[1]) > current then
                redis.call('SET', KEYS[1], ARGV[1], 'KEEPTTL')
            end
            if ttl ~= -1 and ttl < tonumber(ARGV[2]) then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Duration validFromTtl;
    private final Clock clock;

    public JwtBlacklistService(StringRedisTemplate redis,
            @Value("${security.jwt.access-minutes}") long accessMinutes, Clock clock) {
        this.redis = redis;
        this.clock = clock;
        Duration lifetime = Duration.ofMinutes(accessMinutes);
        this.validFromTtl = (lifetime.compareTo(MIN_VALID_FROM_TTL) > 0 ? lifetime : MIN_VALID_FROM_TTL)
                .plus(EXPIRY_MARGIN);
    }

    public void blacklist(String jti, Duration ttl) {
        redis.opsForValue().set(BLACKLIST_PREFIX + jti, "true", ttl.getSeconds(), TimeUnit.SECONDS);
    }

    public boolean isBlacklisted(String jti) {
        if (jti == null) {
            return false;
        }
        Boolean isBlacklisted = redis.hasKey(BLACKLIST_PREFIX + jti);
        return isBlacklisted != null && isBlacklisted;
    }

    /**
     * Revokes every token issued to the user so far, in all services. Call it inside the transaction that changes the
     * account, while holding the write lock on the account row. Login takes a lock on the same row to issue a token,
     * so between this call and the commit no token can be issued from the old account state, and nothing has to be
     * written after the commit. If Redis is down the exception rolls the account change back.
     */
    public void revokeUserTokens(UUID userId) {
        // + 1: a token issued earlier in this very millisecond is revoked as well.
        raiseValidFrom(userId, clock.millis() + 1);
    }

    void raiseValidFrom(UUID userId, long validFromMillis) {
        redis.execute(RAISE_VALID_FROM, List.of(TokenValidFromValidator.key(userId)),
                String.valueOf(validFromMillis), String.valueOf(validFromTtl.toMillis()));
    }
}
