package com.example.auth.service;

import com.example.auth.domain.AppRole;
import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.dto.AppRoleDto;
import com.example.auth.repository.AppRoleRepository;
import com.example.auth.repository.AppUserRoleRepository;
import com.example.auth.security.Caller;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class AppRoleServiceImpl implements AppRoleService {

    private final AppRoleRepository appRoleRepository;
    private final AppUserRoleRepository appUserRoleRepository;
    private final AccountLocks accountLocks;
    private final JwtBlacklistService jwtBlacklistService;

    public AppRoleServiceImpl(AppRoleRepository appRoleRepository, AppUserRoleRepository appUserRoleRepository,
            AccountLocks accountLocks, JwtBlacklistService jwtBlacklistService) {
        this.appRoleRepository = appRoleRepository;
        this.appUserRoleRepository = appUserRoleRepository;
        this.accountLocks = accountLocks;
        this.jwtBlacklistService = jwtBlacklistService;
    }

    @Override
    @Transactional(readOnly = true)
    public AppRoleDto getRoleByName(String name) {
        return new AppRoleDto(appRoleRepository.findByName(parse(name)).orElseThrow(AppRoleServiceImpl::notFound));
    }

    @Override
    @Transactional(readOnly = true)
    public AppRoleDto getRoleById(UUID id) {
        return new AppRoleDto(appRoleRepository.findById(id).orElseThrow(AppRoleServiceImpl::notFound));
    }

    @Override
    @Transactional(readOnly = true)
    public List<AppRoleDto> getAllRoles() {
        return appRoleRepository.findAll().stream().map(AppRoleDto::new).toList();
    }

    @Override
    public void deleteRole(Caller caller, UUID id) {
        // From here on nobody can be granted the role, so the list of holders below is complete.
        AppRole role = appRoleRepository.findByIdForUpdate(id).orElseThrow(AppRoleServiceImpl::notFound);
        // Deleting a role takes it away from everyone who has it, so their tokens must not keep granting it.
        List<UUID> holders = appUserRoleRepository.findUserIdsByRoleId(id);
        accountLocks.lock(caller.id(), holders).requireAdmin();
        appRoleRepository.delete(role);
        holders.forEach(jwtBlacklistService::revokeUserTokens);
    }

    private static RoleName parse(String name) {
        try {
            return RoleName.valueOf(name.toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid role name: " + name);
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found");
    }
}
