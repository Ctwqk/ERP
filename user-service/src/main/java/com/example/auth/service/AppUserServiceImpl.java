package com.example.auth.service;

import com.example.auth.domain.AppRole;
import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.domain.AppUser;
import com.example.auth.domain.AppUserRole;
import com.example.auth.dto.AppUserDto;
import com.example.auth.repository.AppRoleRepository;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.repository.AppUserRoleRepository;
import com.example.auth.security.Caller;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class AppUserServiceImpl implements AppUserService {

    private final AppUserRepository appUserRepository;
    private final AppUserRoleRepository appUserRoleRepository;
    private final PasswordEncoder passwordEncoder;
    private final AppRoleRepository appRoleRepository;
    private final AccountLocks accountLocks;
    private final JwtBlacklistService jwtBlacklistService;

    public AppUserServiceImpl(AppUserRepository appUserRepository, AppUserRoleRepository appUserRoleRepository,
            PasswordEncoder passwordEncoder, AppRoleRepository appRoleRepository,
            AccountLocks accountLocks, JwtBlacklistService jwtBlacklistService) {
        this.appUserRepository = appUserRepository;
        this.appUserRoleRepository = appUserRoleRepository;
        this.passwordEncoder = passwordEncoder;
        this.appRoleRepository = appRoleRepository;
        this.accountLocks = accountLocks;
        this.jwtBlacklistService = jwtBlacklistService;
    }

    @Override
    public AppUserDto createUser(Caller caller, String userName, String email, String password) {
        AppRole defaultRole = appRoleRepository.findByNameForShare(RoleName.USER)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Default role USER is missing"));
        accountLocks.lock(caller.id(), List.of());
        if (appUserRepository.findByEmail(email).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A user with this e-mail already exists");
        }
        AppUser user = new AppUser(userName, email, passwordEncoder.encode(password));
        user.addUserRole(new AppUserRole(user, defaultRole));
        return new AppUserDto(appUserRepository.save(user));
    }

    @Override
    @Transactional(readOnly = true)
    public AppUserDto getUserById(UUID id) {
        return new AppUserDto(find(id));
    }

    @Override
    @Transactional(readOnly = true)
    public AppUserDto getUserByEmail(String email) {
        return new AppUserDto(appUserRepository.findByEmail(email)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found")));
    }

    @Override
    @Transactional(readOnly = true)
    public Page<AppUserDto> searchUsers(String keyword, Boolean active, Pageable pageable) {
        return appUserRepository.search(keyword, active, pageable).map(AppUserDto::new);
    }

    @Override
    public void disableUser(Caller caller, UUID id) {
        lockManaged(caller, id).setActive(false);
        jwtBlacklistService.revokeUserTokens(id);
    }

    @Override
    public void enableUser(Caller caller, UUID id) {
        lockManaged(caller, id).setActive(true);
    }

    @Override
    public void assignRoleToUser(Caller caller, UUID userId, UUID roleId) {
        // Serializes the grant with the deletion of the role, which revokes the tokens of everyone who has it.
        AppRole role = appRoleRepository.findByIdForUpdate(roleId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found"));
        AppUser user = lockManaged(caller, userId);
        if (role.getName() == RoleName.ADMIN && !caller.admin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only ADMIN can grant the ADMIN role");
        }
        if (!appUserRoleRepository.existsByUserIdAndRoleName(userId, role.getName())) {
            user.addUserRole(new AppUserRole(user, role));
        }
    }

    @Override
    public void removeRoleFromUser(Caller caller, UUID userId, UUID roleId) {
        AppUser user = lockManaged(caller, userId);
        user.getUserRoles().stream()
                .filter(ur -> ur.getRole().getId().equals(roleId))
                .findFirst()
                .ifPresentOrElse(user::removeUserRole,
                        () -> {
                            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User does not have this role");
                        });
        jwtBlacklistService.revokeUserTokens(userId);
    }

    @Override
    public void changePassword(Caller caller, String oldPassword, String newPassword) {
        AppUser user = lock(caller, caller.id());
        if (!passwordEncoder.matches(oldPassword, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Old password is incorrect");
        }
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        jwtBlacklistService.revokeUserTokens(caller.id());
    }

    @Override
    public AppUserDto updateUser(Caller caller, AppUserDto dto) {
        if (dto.getId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "User id is required");
        }
        boolean self = dto.getId().equals(caller.id());
        if (!self && !caller.manager()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You can only edit your own account");
        }
        AppUser user = self ? lock(caller, dto.getId()) : lockManaged(caller, dto.getId());
        if (dto.getEmail() != null && !dto.getEmail().equalsIgnoreCase(user.getEmail())
                && appUserRepository.findByEmail(dto.getEmail()).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A user with this e-mail already exists");
        }
        if (dto.getName() != null) {
            user.setName(dto.getName());
        }
        if (dto.getEmail() != null) {
            user.setEmail(dto.getEmail());
        }
        if (dto.getActive() != null && caller.manager()) {
            user.setActive(dto.getActive());
            if (!dto.getActive()) {
                jwtBlacklistService.revokeUserTokens(user.getId());
            }
        }
        return new AppUserDto(user);
    }

    @Override
    public void deleteUser(Caller caller, UUID id) {
        appUserRepository.delete(lockManaged(caller, id));
        jwtBlacklistService.revokeUserTokens(id);
    }

    @Override
    @Transactional(readOnly = true)
    public void requireActive(UUID id) {
        if (!appUserRepository.existsByIdAndActiveTrue(id)) {
            throw AccountLocks.callerDisabled();
        }
    }

    private AppUser lock(Caller caller, UUID id) {
        AppUser user = accountLocks.lock(caller.id(), List.of(id)).get(id);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        }
        return user;
    }

    /** HR may manage everyone except administrators; ADMIN may manage anyone. */
    private AppUser lockManaged(Caller caller, UUID id) {
        AppUser user = lock(caller, id);
        if (!caller.admin() && user.getRoles().contains(RoleName.ADMIN.name())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only ADMIN can manage an ADMIN account");
        }
        return user;
    }

    private AppUser find(UUID id) {
        return appUserRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
    }
}
