package com.example.auth.service;

import com.example.auth.domain.AppUser;
import com.example.auth.repository.AppUserRepository;
import java.util.Collection;
import java.util.HashMap;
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
 * caller cannot be disabled between the check and the change, and no change overwrites a concurrent one.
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
     * @return the accounts that exist, by id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, AppUser> lock(UUID callerId, Collection<UUID> accountIds) {
        TreeSet<UUID> ids = new TreeSet<>(accountIds);
        ids.add(callerId);
        Map<UUID, AppUser> locked = new HashMap<>();
        for (UUID id : ids) {
            users.findByIdForUpdate(id).ifPresent(user -> locked.put(id, user));
        }
        AppUser caller = locked.get(callerId);
        if (caller == null || !caller.getActive()) {
            throw callerDisabled();
        }
        return locked;
    }

    static ResponseStatusException callerDisabled() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Your account is disabled");
    }
}
