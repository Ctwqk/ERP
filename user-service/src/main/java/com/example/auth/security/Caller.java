package com.example.auth.security;

import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The authenticated user behind a request and what the verified token allows at most. The token can be outdated in both
 * directions, so this alone never grants anything: {@link com.example.auth.service.AccountLocks} combines it with the
 * roles in the database.
 *
 * @param tokenAdmin   the token has the role ADMIN
 * @param tokenManager the token has the role ADMIN or HR
 */
public record Caller(UUID id, boolean tokenAdmin, boolean tokenManager) {

    public static Caller current() {
        return from(SecurityContextHolder.getContext().getAuthentication());
    }

    /** Uses the authorities that were read from the verified token, the same ones as {@code @PreAuthorize}. */
    public static Caller from(Authentication authentication) {
        UUID id = SecurityUtils.userIdOrThrow(authentication);
        var authorities = AuthorityUtils.authorityListToSet(authentication.getAuthorities());
        boolean admin = authorities.contains("ROLE_ADMIN");
        return new Caller(id, admin, admin || authorities.contains("ROLE_HR"));
    }
}
