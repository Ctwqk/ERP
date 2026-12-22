package com.example.auth.service;

import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.domain.AppUser;
import com.example.auth.repository.AppUserRepository;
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
 * What the caller may do is decided by the roles in the database at that point, never by those in the token: the token
 * may have been validated before the request had to wait for a change that took the role away.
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
     * @return the accounts that exist and the caller's current roles
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccounts lock(UUID callerId, Collection<UUID> accountIds) {
        TreeSet<UUID> ids = new TreeSet<>(accountIds);
        ids.add(callerId);
        Map<UUID, AppUser> locked = new HashMap<>();
        for (UUID id : ids) {
            users.findByIdForUpdate(id).ifPresent(user -> locked.put(id, user));
        }
        return new LockedAccounts(currentRoles(locked.get(callerId)), locked);
    }

    /**
     * For reads that need a role: waits for changes of the caller's account and keeps new ones out until the
     * surrounding transaction (which must not be read-only) ends, without excluding other reads.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccounts lockForRead(UUID callerId) {
        return new LockedAccounts(currentRoles(users.findByIdForShare(callerId).orElse(null)), Map.of());
    }

    private static List<String> currentRoles(AppUser caller) {
        if (caller == null || !caller.getActive()) {
            throw callerDisabled();
        }
        return caller.getRoles();
    }

    /** @param callerRoles read from the database under the lock */
    public record LockedAccounts(List<String> callerRoles, Map<UUID, AppUser> accounts) {

        public boolean callerIsAdmin() {
            return callerRoles.contains(RoleName.ADMIN.name());
        }

        /** ADMIN or HR. */
        public boolean callerIsManager() {
            return callerIsAdmin() || callerRoles.contains(RoleName.HR.name());
        }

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
