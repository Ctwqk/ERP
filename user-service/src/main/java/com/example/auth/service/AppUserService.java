package com.example.auth.service;

import com.example.auth.dto.AppUserDto;
import com.example.auth.security.Caller;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * Every method that takes a {@link Caller} fails with 403 when the caller's account is disabled or gone or does not
 * have the required role in both the token and the database (the same role in both). ADMIN and HR may do everything
 * here, unless noted otherwise, but HR cannot touch ADMIN accounts. The check and the action happen under the same row
 * locks (see {@link AccountLocks}).
 */
public interface AppUserService {
    AppUserDto createUser(Caller caller, String userName, String email, String password);

    AppUserDto getUserById(UUID id);

    AppUserDto getUserByEmail(Caller caller, String email);

    Page<AppUserDto> searchUsers(Caller caller, String keyword, Boolean active, Pageable pageable);

    void disableUser(Caller caller, UUID id);

    void enableUser(Caller caller, UUID id);

    /** Only ADMIN can grant ADMIN. */
    void assignRoleToUser(Caller caller, UUID userId, UUID roleId);

    void removeRoleFromUser(Caller caller, UUID userId, UUID roleId);

    /** Everyone can change their own. */
    void changePassword(Caller caller, String oldPassword, String newPassword);

    /**
     * Patches name, e-mail and (for managers) the active flag; null fields are left alone. Callers who are not
     * managers can only update themselves.
     */
    AppUserDto updateUser(Caller caller, AppUserDto user);

    /** Only ADMIN. */
    void deleteUser(Caller caller, UUID id);

    /** Fails with 403 unless the account exists and is active right now. For reads that need no role. */
    void requireActive(UUID id);
}
