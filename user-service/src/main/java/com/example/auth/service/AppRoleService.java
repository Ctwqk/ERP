package com.example.auth.service;

import com.example.auth.dto.AppRoleDto;
import com.example.auth.security.Caller;
import java.util.List;
import java.util.UUID;

public interface AppRoleService {
    AppRoleDto getRoleById(UUID id);

    AppRoleDto getRoleByName(String name);

    List<AppRoleDto> getAllRoles();

    /** Also revokes the tokens of everyone who had the role. Fails with 403 when the caller's account is disabled. */
    void deleteRole(Caller caller, UUID id);
}
