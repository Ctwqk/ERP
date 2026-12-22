package com.example.auth.service;

import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.domain.AppUser;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.security.Caller;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Row locks for account changes. Every change locks the caller and all affected accounts before it reads them, so the
 * caller cannot be disabled or lose a role between the check and the change, and no change overwrites a concurrent one.
 * The caller has a role only if both the verified token and the database at that point have that same role. The token
 * alone is not enough because it may have been validated before the request had to wait for a change that took the
 * role away. The database alone is not enough because a token must not gain a role that was granted after it was
 * issued. So a token with only HR gives no privilege to someone who is only ADMIN by now, nor the other way round.
 *
 * <p>Lock order, to rule out deadlocks: first the role row (if a role is involved), then accounts by ascending id.
 */
@Component
public class AccountLocks {

    private final AppUserRepository users;

    public AccountLocks(AppUserRepository users) {
        this.users = users;
    }

    /**
     * Locks the caller and the given accounts until the surrounding transaction ends, and fails with 403 unless the
     * caller's account exists and is active. Must run before the transaction loads any of these accounts: Hibernate
     * would return the older state it already has.
     *
     * @return the accounts that exist and the caller's effective privileges
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccounts lock(Caller caller, Collection<UUID> accountIds) {
        TreeSet<UUID> ids = new TreeSet<>(accountIds);
        ids.add(caller.id());
        Map<UUID, AppUser> locked = new HashMap<>();
        for (UUID id : ids) {
            users.findByIdForUpdate(id).ifPresent(user -> locked.put(id, user));
        }
        return withPrivileges(caller, locked.get(caller.id()), locked);
    }

    /**
     * For reads that need a role: waits for changes of the caller's account and keeps new ones out until the
     * surrounding transaction (which must not be read-only) ends, without excluding other reads.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccounts lockForRead(Caller caller) {
        return withPrivileges(caller, users.findByIdForShare(caller.id()).orElse(null), Map.of());
    }

    /** @param account the caller's account, read from the database under the lock */
    private static LockedAccounts withPrivileges(Caller caller, AppUser account, Map<UUID, AppUser> locked) {
        if (account == null || !account.getActive()) {
            throw callerDisabled();
        }
        List<String> roles = account.getRoles();
        boolean admin = caller.tokenAdmin() && roles.contains(RoleName.ADMIN.name());
        boolean hr = caller.tokenHr() && roles.contains(RoleName.HR.name());
        return new LockedAccounts(admin, admin || hr, locked);
    }

    /**
     * @param callerIsAdmin   ADMIN according to both the token and the database
     * @param callerIsManager ADMIN according to both, or HR according to both
     */
    public record LockedAccounts(boolean callerIsAdmin, boolean callerIsManager, Map<UUID, AppUser> accounts) {

        public LockedAccounts requireAdmin() {
            if (!callerIsAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only ADMIN can do this");
            }
            return this;
        }

        public LockedAccounts requireManager() {
            if (!callerIsManager()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only ADMIN and HR can do this");
            }
            return this;
        }

        public AppUser get(UUID id) {
            AppUser user = accounts.get(id);
            if (user == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
            }
            return user;
        }
    }

    static ResponseStatusException callerDisabled() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Your account is disabled");
    }
}
