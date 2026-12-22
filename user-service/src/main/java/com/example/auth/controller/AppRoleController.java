package com.example.auth.controller;

import com.example.auth.dto.AppRoleDto;
import com.example.auth.security.Caller;
import com.example.auth.security.SecurityUtils;
import com.example.auth.service.AppRoleService;
import com.example.auth.service.AppUserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/roles")
@Tag(name = "Roles")
public class AppRoleController {
    private final AppRoleService appRoleService;
    private final AppUserService appUserService;

    public AppRoleController(AppRoleService appRoleService, AppUserService appUserService) {
        this.appRoleService = appRoleService;
        this.appUserService = appUserService;
    }

    @GetMapping
    public List<AppRoleDto> list() {
        requireActiveCaller();
        return appRoleService.getAllRoles();
    }

    @GetMapping("/{id}")
    public AppRoleDto getById(@PathVariable UUID id) {
        requireActiveCaller();
        return appRoleService.getRoleById(id);
    }

    @GetMapping("/by-name/{name}")
    @Operation(summary = "Find a role by name",
            description = "Allowed names: ADMIN, HR, SALE, FINANCE, MANAGER, EMPLOYEE, USER, GUEST")
    public AppRoleDto getByName(@PathVariable String name) {
        requireActiveCaller();
        return appRoleService.getRoleByName(name);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    public void delete(@PathVariable UUID id) {
        appRoleService.deleteRole(Caller.current(), id);
    }

    private void requireActiveCaller() {
        appUserService.requireActive(SecurityUtils.currentUserIdOrThrow());
    }
}
