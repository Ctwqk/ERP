package com.example.auth.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.UUID;

public final class SecurityUtils {
    private SecurityUtils() {
    }

    public static UUID currentUserIdOrThrow() {
        return userIdOrThrow(SecurityContextHolder.getContext().getAuthentication());
    }

    static UUID userIdOrThrow(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new IllegalStateException("No JWT principal");
        }
        UUID uid = com.example.common.security.JwtUsers.userId(jwt);
        if (uid == null) {
            throw new IllegalStateException("Token has no uid claim");
        }
        return uid;
    }
}
