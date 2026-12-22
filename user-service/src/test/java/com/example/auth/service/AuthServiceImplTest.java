package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.auth.domain.AppUser;
import com.example.auth.dto.LoginRequest;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.repository.AppUserRepository.Credentials;
import com.example.auth.security.JwtIssuer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.server.ResponseStatusException;

class AuthServiceImplTest {

    private static final int COST = 5;

    private final AppUserRepository users = mock(AppUserRepository.class);
    private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(COST));
    private final JwtIssuer issuer = mock(JwtIssuer.class);
    private final AuthServiceImpl service = new AuthServiceImpl(users, encoder, issuer,
            mock(JwtBlacklistService.class), mock(JwtDecoder.class));
    private final AppUser eve = new AppUser("Eve", "eve@erp.test", new BCryptPasswordEncoder(COST).encode("secret-1"));

    @BeforeEach
    void setUp() {
        eve.setId(UUID.randomUUID());
        when(users.findCredentialsByEmail(eve.getEmail()))
                .thenReturn(Optional.of(new Credentials(eve.getId(), eve.getPasswordHash())));
        when(users.findByIdForShare(eve.getId())).thenReturn(Optional.of(eve));
    }

    private ResponseStatusException failedLogin(String email, String password) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        assertThatThrownBy(() -> service.login(new LoginRequest(email, password))).satisfies(failure::set);
        assertThat(failure.get()).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(issuer);
        return (ResponseStatusException) failure.get();
    }

    @Test
    void unknownEmailCostsTheSameHashingWorkAndGetsTheSameAnswerAsAWrongPassword() {
        ResponseStatusException wrongPassword = failedLogin("eve@erp.test", "guess");
        ResponseStatusException unknownEmail = failedLogin("nobody@erp.test", "guess");

        assertThat(unknownEmail.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknownEmail.getStatusCode()).isEqualTo(wrongPassword.getStatusCode());
        assertThat(unknownEmail.getReason()).isEqualTo(wrongPassword.getReason());

        ArgumentCaptor<String> hashes = ArgumentCaptor.forClass(String.class);
        verify(encoder, times(2)).matches(eq("guess"), hashes.capture());
        assertThat(hashes.getAllValues().get(0)).isEqualTo(eve.getPasswordHash());
        // a complete BCrypt hash of the same cost; anything malformed would be rejected without hashing
        assertThat(hashes.getAllValues().get(1)).matches("\\$2a\\$05\\$[./A-Za-z0-9]{53}")
                .isNotEqualTo(eve.getPasswordHash());
    }

    @Test
    void disabledAccountIsOnlyRevealedToWhoeverKnowsThePassword() {
        eve.setActive(false);

        assertThat(failedLogin("eve@erp.test", "guess").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(failedLogin("eve@erp.test", "secret-1").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void tokenIsIssuedFromTheStateReadUnderTheLock() {
        AtomicReference<Instant> locked = new AtomicReference<>();
        when(users.findByIdForShare(eve.getId())).thenAnswer(inv -> {
            locked.set(Instant.now());
            return Optional.of(eve);
        });
        when(issuer.issueToken(eq(eve.getId()), eq("eve@erp.test"), eq(List.of()), any())).thenReturn("token");

        assertThat(service.login(new LoginRequest("eve@erp.test", "secret-1")).accessToken()).isEqualTo("token");

        // A date from before the lock could be older than a revocation this login had to wait for.
        ArgumentCaptor<Instant> issuedAt = ArgumentCaptor.forClass(Instant.class);
        verify(issuer).issueToken(any(), any(), any(), issuedAt.capture());
        assertThat(issuedAt.getValue()).isAfterOrEqualTo(locked.get());
    }

    @Test
    void passwordChangedOrAccountDeletedDuringTheLoginIsRejected() {
        when(users.findByIdForShare(eve.getId())).thenAnswer(inv -> {
            eve.setPasswordHash("changed");
            return Optional.of(eve);
        });
        assertThat(failedLogin("eve@erp.test", "secret-1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        when(users.findByIdForShare(eve.getId())).thenReturn(Optional.empty());
        assertThat(failedLogin("eve@erp.test", "secret-1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void wrongPasswordLocksNothing() {
        failedLogin("eve@erp.test", "guess");

        verify(users, never()).findByIdForShare(any());
    }
}
