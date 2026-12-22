package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class JwtBlacklistServiceTest {

    private final UUID user = UUID.randomUUID();
    private final String key = "jwt:valid_from:" + user;
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JwtBlacklistService service = new JwtBlacklistService(redis, 60);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void storesTheCurrentTimeForLongerThanAnyTokenIsAccepted() {
        long before = System.currentTimeMillis();
        service.revokeUserTokens(user);
        long after = System.currentTimeMillis();

        ArgumentCaptor<String> validFrom = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Duration> ttl = ArgumentCaptor.forClass(Duration.class);
        verify(values).set(eq(key), validFrom.capture(), ttl.capture());
        assertThat(Long.parseLong(validFrom.getValue())).isBetween(before, after);
        assertThat(ttl.getValue()).isGreaterThan(Duration.ofMinutes(60).plusSeconds(60)); // lifetime + clock skew
    }

    @Test
    void movesTheTimestampPastTheCommitOfTheAccountChange() throws Exception {
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.revokeUserTokens(user);
            verify(values, times(1)).set(eq(key), anyString(), eq(Duration.ofMinutes(62)));

            Thread.sleep(5);
            long committed = System.currentTimeMillis();
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

            ArgumentCaptor<String> validFrom = ArgumentCaptor.forClass(String.class);
            verify(values, times(2)).set(eq(key), validFrom.capture(), eq(Duration.ofMinutes(62)));
            assertThat(Long.parseLong(validFrom.getAllValues().get(0))).isLessThan(committed);
            assertThat(Long.parseLong(validFrom.getAllValues().get(1))).isGreaterThanOrEqualTo(committed);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
