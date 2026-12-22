package com.example.auth.security;

import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The authenticated user behind a request and what the verified token allows at most. The token can be outdated in both
 * directions, so this alone never grants anything: {@link com.example.auth.service.AccountLocks} combines it with the
 * roles in the database, role by role. That is why ADMIN does not imply HR here.
 *
 * @param tokenAdmin the token has the role ADMIN
 * @param tokenHr    the token has the role HR
 */
public record Caller(UUID id, boolean tokenAdmin, boolean tokenHr) {

    public static Caller current() {
        return from(SecurityContextHolder.getContext().getAuthentication());
    }

    /** Uses the authorities that were read from the verified token, the same ones as {@code @PreAuthorize}. */
    public static Caller from(Authentication authentication) {
        UUID id = SecurityUtils.userIdOrThrow(authentication);
        var authorities = AuthorityUtils.authorityListToSet(authentication.getAuthorities());
        return new Caller(id, authorities.contains("ROLE_ADMIN"), authorities.contains("ROLE_HR"));
    }
}
