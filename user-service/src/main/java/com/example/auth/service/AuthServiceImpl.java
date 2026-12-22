package com.example.auth.service;

import com.example.auth.domain.AppUser;
import com.example.auth.dto.LoginRequest;
import com.example.auth.dto.LoginResponse;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.repository.AppUserRepository.Credentials;
import com.example.auth.security.JwtIssuer;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class AuthServiceImpl implements AuthService {
    private final AppUserRepository appUserRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtIssuer jwtIssuer;
    private final JwtBlacklistService jwtBlacklistService;
    private final JwtDecoder jwtDecoder;
    private final String unknownUserPasswordHash;

    public AuthServiceImpl(AppUserRepository appUserRepository, PasswordEncoder passwordEncoder, JwtIssuer jwtIssuer,
            JwtBlacklistService jwtBlacklistService, JwtDecoder jwtDecoder) {
        this.appUserRepository = appUserRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtIssuer = jwtIssuer;
        this.jwtBlacklistService = jwtBlacklistService;
        this.jwtDecoder = jwtDecoder;
        // Made with the real encoder so that checking it costs exactly as much as checking a real user's hash.
        this.unknownUserPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    @Override
    public LoginResponse login(LoginRequest request) {
        Credentials credentials = appUserRepository.findCredentialsByEmail(request.email()).orElse(null);
        // Same answer and same hashing work for "no such user" and "wrong password", so neither the response nor its
        // timing reveals which e-mails exist.
        boolean passwordMatches = passwordEncoder.matches(request.password(),
                credentials != null ? credentials.passwordHash() : unknownUserPasswordHash);
        if (credentials == null || !passwordMatches) {
            throw badCredentials();
        }
        // Account changes hold a write lock on this row from before they revoke the tokens until they commit. With
        // this lock the token is therefore either issued before the revocation, which then covers it, or it is issued
        // from the state after the change. Taken after the slow password check, so guessing passwords locks nothing.
        AppUser user = appUserRepository.findByIdForShare(credentials.id()).orElseThrow(AuthServiceImpl::badCredentials);
        if (!user.getPasswordHash().equals(credentials.passwordHash())) {
            throw badCredentials(); // changed since it was checked
        }
        if (!Boolean.TRUE.equals(user.getActive())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is disabled");
        }
        return new LoginResponse(jwtIssuer.issueToken(user.getId(), user.getEmail(),
                user.getRoles().stream().map(r -> "ROLE_" + r).toList(), Instant.now()));
    }

    private static ResponseStatusException badCredentials() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad credentials");
    }

    @Override
    public void logout(String token) {
        if (token == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token is required");
        }
        Jwt jwt;
        try {
            jwt = jwtDecoder.decode(token); // also rejects expired, foreign and already-revoked tokens
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid token");
        }

        String jti = jwt.getId();
        Instant exp = jwt.getExpiresAt();
        if (jti == null || exp == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token missing jti/exp");
        }
        // keep the revocation entry only until the token would have expired anyway
        Duration ttl = Duration.between(Instant.now(), exp);
        if (!ttl.isNegative() && !ttl.isZero()) {
            jwtBlacklistService.blacklist(jti, ttl);
        }
    }
}
