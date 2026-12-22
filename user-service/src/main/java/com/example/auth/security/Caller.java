package com.example.auth.security;

import java.util.UUID;

/**
 * The authenticated user behind a request. The roles come from the token, so they can be outdated; whether the account
 * is still active is not known here and has to be read from the database.
 *
 * @param manager ADMIN or HR
 */
public record Caller(UUID id, boolean admin, boolean manager) {

    public static Caller current() {
        return new Caller(SecurityUtils.currentUserIdOrThrow(), SecurityUtils.hasAnyRole("ADMIN"),
                SecurityUtils.hasAnyRole("ADMIN", "HR"));
    }
}
