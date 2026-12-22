package com.example.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.auth.domain.AppRole;
import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.domain.AppUser;
import com.example.auth.domain.AppUserRole;
import com.example.auth.dto.AppUserDto;
import com.example.auth.dto.ChangePasswordRequest;
import com.example.auth.dto.CreateUserRequest;
import com.example.auth.repository.AppRoleRepository;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.repository.AppUserRoleRepository;
import com.example.auth.service.AccountLocks;
import com.example.auth.service.AppRoleServiceImpl;
import com.example.auth.service.AppUserServiceImpl;
import com.example.auth.service.JwtBlacklistService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

/**
 * Someone whose account is disabled or deleted cannot use any account or role endpoint, and someone who lost a role
 * cannot use what the role allowed, even with a token that passed validation and still says ADMIN or HR. Someone who
 * got a role cannot use it with an older token. Real controllers and services on mocked repositories.
 */
class DisabledCallerTest {

    private final UUID self = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final AppUser me = new AppUser("Me", "me@erp.test", new BCryptPasswordEncoder(4).encode("my-password"));
    private final AppUser someone = new AppUser("Other", "other@erp.test", "x");
    private final AppRole role = new AppRole(RoleName.USER);
    private final AppRole administrator = new AppRole(RoleName.ADMIN);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final AppRoleRepository roles = mock(AppRoleRepository.class);
    private final AppUserRoleRepository userRoles = mock(AppUserRoleRepository.class);
    private final JwtBlacklistService tokens = mock(JwtBlacklistService.class);
    private final AccountLocks locks = new AccountLocks(users);
    private final AppUserServiceImpl userService = new AppUserServiceImpl(users, userRoles,
            new BCryptPasswordEncoder(4), roles, locks, tokens);
    private final AppRoleServiceImpl roleService = new AppRoleServiceImpl(roles, userRoles, locks, tokens);
    private final AppUserController userController = new AppUserController(userService, roleService);
    private final AppRoleController roleController = new AppRoleController(roleService, userService);

    @BeforeEach
    void setUp() {
        me.setId(self);
        me.setActive(false);
        someone.setId(other);
        role.setId(UUID.randomUUID());
        when(users.existsByIdAndActiveTrue(self)).thenReturn(false);
        when(users.findByIdForUpdate(self)).thenReturn(Optional.of(me));
        when(users.findByIdForShare(self)).thenReturn(Optional.of(me));
        when(users.findByIdForUpdate(other)).thenReturn(Optional.of(someone));
        administrator.setId(UUID.randomUUID());
        when(roles.findByName(any())).thenReturn(Optional.of(role));
        when(roles.findByName(RoleName.ADMIN)).thenReturn(Optional.of(administrator));
        when(roles.findByIdForUpdate(administrator.getId())).thenReturn(Optional.of(administrator));
        when(roles.findByNameForShare(any())).thenReturn(Optional.of(role));
        when(roles.findByIdForUpdate(role.getId())).thenReturn(Optional.of(role));
        lenient().when(userRoles.findUserIdsByRoleId(role.getId())).thenReturn(List.of(other));
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                Jwt.withTokenValue("t").header("alg", "none").claim("uid", self.toString())
                        .claim("roles", List.of(role)).build(), AuthorityUtils.createAuthorityList(role)));
    }

    private static AppUserDto patch(UUID id) {
        AppUserDto dto = new AppUserDto();
        dto.setId(id);
        dto.setName("changed");
        dto.setActive(true);
        return dto;
    }

    private Map<String, ThrowingCallable> endpoints() {
        Map<String, ThrowingCallable> calls = new LinkedHashMap<>();
        calls.put("me", userController::me);
        calls.put("list", () -> userController.list(null, null, Pageable.unpaged()));
        calls.put("getById", () -> userController.getById(other));
        calls.put("getByEmail", () -> userController.getByEmail("other@erp.test"));
        calls.put("update self", () -> userController.update(patch(self)));
        calls.put("update other", () -> userController.update(patch(other)));
        calls.put("createUser",
                () -> userController.createUser(new CreateUserRequest("Alt", "alt@erp.test", "alt-password")));
        calls.put("assignRole self", () -> userController.assignRole(self, "USER"));
        calls.put("assignRole ADMIN self", () -> userController.assignRole(self, "ADMIN"));
        calls.put("assignRole other", () -> userController.assignRole(other, "USER"));
        calls.put("removeRole", () -> userController.removeRole(other, role.getId()));
        calls.put("changePassword",
                () -> userController.changePassword(new ChangePasswordRequest("my-password", "new-password")));
        calls.put("disableUser", () -> userController.disableUser(other));
        calls.put("enableUser self", () -> userController.enableUser(self));
        calls.put("enableUser other", () -> userController.enableUser(other));
        calls.put("delete user", () -> userController.delete(other));
        calls.put("list roles", roleController::list);
        calls.put("get role", () -> roleController.getById(role.getId()));
        calls.put("get role by name", () -> roleController.getByName("USER"));
        calls.put("delete role", () -> roleController.delete(role.getId()));
        return calls;
    }

    @TestFactory
    Stream<DynamicTest> disabledCallerIsRejectedEverywhere() {
        return Stream.of("ROLE_ADMIN", "ROLE_HR").flatMap(tokenRole -> endpoints().entrySet().stream()
                .map(e -> DynamicTest.dynamicTest(tokenRole + " " + e.getKey(), () -> {
                    loginAs(tokenRole);
                    assertRejectedWithoutChange(e.getValue());
                })));
    }

    @TestFactory
    Stream<DynamicTest> deletedCallerIsRejectedEverywhere() {
        return endpoints().entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(), () -> {
            when(users.findByIdForUpdate(self)).thenReturn(Optional.empty());
            when(users.findByIdForShare(self)).thenReturn(Optional.empty());
            loginAs("ROLE_ADMIN");
            assertRejectedWithoutChange(e.getValue());
        }));
    }

    private void loginWith(RoleName inToken, RoleName inDatabase) {
        me.setActive(true);
        me.getUserRoles().clear();
        me.addUserRole(new AppUserRole(me, new AppRole(inDatabase)));
        loginAs("ROLE_" + inToken);
    }

    private Stream<DynamicTest> rejected(RoleName inToken, RoleName inDatabase, List<String> calls) {
        String roles = "token " + inToken + ", database " + inDatabase + ": ";
        return calls.stream().map(name -> DynamicTest.dynamicTest(roles + name, () -> {
            loginWith(inToken, inDatabase);
            ThrowingCallable call = endpoints().get(name);
            assertThat(call).as(name).isNotNull();

            assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                    e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

            assertThat(me.getRoles()).containsExactly(inDatabase.name());
            assertNothingChanged();
        }));
    }

    @TestFactory
    Stream<DynamicTest> roleMustBeInTheTokenAndInTheDatabase() {
        List<String> managerCalls = List.of("list", "getByEmail", "update other", "createUser", "assignRole self",
                "assignRole other", "assignRole ADMIN self", "removeRole", "disableUser", "enableUser self",
                "enableUser other", "delete user", "delete role");
        List<String> adminCalls = List.of("assignRole ADMIN self", "delete user", "delete role");
        return Stream.of(
                rejected(RoleName.ADMIN, RoleName.USER, managerCalls),
                rejected(RoleName.HR, RoleName.USER, managerCalls),
                rejected(RoleName.ADMIN, RoleName.HR, adminCalls),
                rejected(RoleName.USER, RoleName.HR, managerCalls),
                rejected(RoleName.USER, RoleName.ADMIN, managerCalls),
                rejected(RoleName.HR, RoleName.ADMIN, adminCalls)).flatMap(calls -> calls);
    }

    @Test
    void newTokenAllowsWhatTheNewRoleAllows() {
        loginWith(RoleName.HR, RoleName.HR);
        AppUserDto patch = patch(other);
        patch.setActive(false);
        userController.update(patch);
        assertThat(someone.getName()).isEqualTo("changed");
        assertThat(someone.getActive()).isFalse();

        loginWith(RoleName.ADMIN, RoleName.ADMIN);
        userController.assignRole(other, "ADMIN");
        assertThat(someone.getRoles()).containsExactly("ADMIN");
        userController.enableUser(other);
        assertThat(someone.getActive()).isTrue();
        userController.delete(other);
        verify(users).delete(someone);
    }

    @Test
    void newManagerWithAnOldTokenCanEditItselfButNotItsActiveFlag() {
        loginWith(RoleName.USER, RoleName.HR);
        AppUserDto patch = patch(self);
        patch.setActive(false);

        userController.update(patch);

        assertThat(me.getName()).isEqualTo("changed");
        assertThat(me.getActive()).isTrue();
        verifyNoInteractions(tokens);
    }

    @Test
    void formerManagerCanStillEditItselfButNotItsActiveFlag() {
        me.setActive(true);
        loginAs("ROLE_ADMIN");
        AppUserDto patch = patch(self);
        patch.setActive(false);

        userController.update(patch);

        assertThat(me.getName()).isEqualTo("changed");
        assertThat(me.getActive()).isTrue();
        verifyNoInteractions(tokens);
    }

    private void assertRejectedWithoutChange(ThrowingCallable call) {
        String passwordHash = me.getPasswordHash();

        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        assertThat(me.getActive()).isFalse();
        assertThat(me.getRoles()).isEmpty();
        assertThat(me.getPasswordHash()).isEqualTo(passwordHash);
        assertNothingChanged();
    }

    private void assertNothingChanged() {
        assertThat(someone.getActive()).isTrue();
        assertThat(someone.getName()).isEqualTo("Other");
        assertThat(someone.getRoles()).isEmpty();
        verify(users, never()).save(any());
        verify(users, never()).delete(any());
        verify(roles, never()).delete(any());
        verifyNoInteractions(tokens);
    }
}
