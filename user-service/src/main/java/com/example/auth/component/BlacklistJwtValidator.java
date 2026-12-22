package com.example.auth.component;

import com.example.auth.service.JwtBlacklistService;
import com.example.common.security.TokenValidFromValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * Rejects access tokens that were revoked one by one through {@code POST /auth/logout}, or all at once because the
 * account was disabled, deleted, lost a role or changed its password.
 */
@Component
public class BlacklistJwtValidator implements OAuth2TokenValidator<Jwt> {

    private final JwtBlacklistService blacklistService;
    private final TokenValidFromValidator validFromValidator;

    public BlacklistJwtValidator(JwtBlacklistService blacklistService, TokenValidFromValidator validFromValidator) {
        this.blacklistService = blacklistService;
        this.validFromValidator = validFromValidator;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        String jti = jwt.getId();
        if (jti != null && blacklistService.isBlacklisted(jti)) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Token has been revoked", null));
        }
        return validFromValidator.validate(jwt);
    }
}
