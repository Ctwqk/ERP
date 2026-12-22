package com.example.auth.security;

import java.util.UUID;

/**
 * The authenticated user behind a request. Deliberately only the id: the roles in the token, and whether the account
 * is active, can be outdated by the time a change gets its row locks, so services read both from the database (see
 * {@link com.example.auth.service.AccountLocks}).
 */
public record Caller(UUID id) {

    public static Caller current() {
        return new Caller(SecurityUtils.currentUserIdOrThrow());
    }
}
