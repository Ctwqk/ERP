package com.example.auth.service;

import com.example.common.security.TokenValidFromValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class JwtBlacklistService {
    private static final String BLACKLIST_PREFIX = "jwt:bl:";

    /** Resource servers accept a token for up to 60 s after it expired (clock skew), so entries outlive that. */
    private static final Duration EXPIRY_MARGIN = Duration.ofMinutes(2);

    private final StringRedisTemplate redis;
    private final Duration validFromTtl;

    public JwtBlacklistService(StringRedisTemplate redis,
            @Value("${security.jwt.access-minutes}") long accessMinutes) {
        this.redis = redis;
        this.validFromTtl = Duration.ofMinutes(accessMinutes).plus(EXPIRY_MARGIN);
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
     * Revokes every token issued to the user so far, in all services. Inside a transaction the timestamp is written
     * twice: immediately, so the account change is rolled back when Redis is down, and again after the commit, to
     * catch a login that still read the old account state while the change was in progress.
     */
    public void revokeUserTokens(UUID userId) {
        storeValidFrom(userId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    storeValidFrom(userId);
                }
            });
        }
    }

    private void storeValidFrom(UUID userId) {
        redis.opsForValue().set(TokenValidFromValidator.key(userId), String.valueOf(Instant.now().toEpochMilli()),
                validFromTtl);
    }
}
