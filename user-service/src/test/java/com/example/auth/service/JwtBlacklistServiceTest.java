package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** What is sent to Redis; {@link TokenRevocationIT} covers what the script does there. */
class JwtBlacklistServiceTest {

    private final UUID user = UUID.randomUUID();
    private final List<String> key = List.of("jwt:valid_from:" + user);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @ParameterizedTest
    @CsvSource({
            "5, 1442",      // reduced: tokens issued with the previous, longer lifetime are still around
            "60, 1442",
            "2880, 2882"})  // longer than the minimum: lifetime + clock skew
    void coversTokensOfThisMillisecondForLongerThanAnyTokenIsAccepted(long accessMinutes, long ttlMinutes) {
        long before = System.currentTimeMillis();
        new JwtBlacklistService(redis, accessMinutes).revokeUserTokens(user);
        long after = System.currentTimeMillis();

        ArgumentCaptor<String> validFrom = ArgumentCaptor.forClass(String.class);
        verify(redis).execute(any(RedisScript.class), eq(key), validFrom.capture(),
                eq(String.valueOf(Duration.ofMinutes(ttlMinutes).toMillis())));
        assertThat(Long.parseLong(validFrom.getValue())).isBetween(before + 1, after + 1);
    }

    /** The row lock keeps logins out until the commit, so there is no write after it that could get lost. */
    @Test
    void writesOnceBeforeTheCommitAndNothingAfterIt() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            new JwtBlacklistService(redis, 60).revokeUserTokens(user);

            verify(redis).execute(any(RedisScript.class), eq(key), any(), any());
            verifyNoMoreInteractions(redis);
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void reportsThatRedisIsDown() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThatThrownBy(() -> new JwtBlacklistService(redis, 60).revokeUserTokens(user))
                .isInstanceOf(RedisConnectionFailureException.class);
    }
}
