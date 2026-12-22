package com.example.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.example.auth.dto.AppUserDto;
import com.example.auth.dto.CreateUserRequest;
import com.example.auth.service.AppRoleService;
import com.example.auth.service.AppUserService;
import java.util.List;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

/** A manager whose account is disabled cannot manage accounts, even with a token that still says ADMIN or HR. */
class AppUserControllerTest {

    private final UUID self = UUID.randomUUID();
    private final AppUserService users = mock(AppUserService.class);
    private final AppRoleService roles = mock(AppRoleService.class);
    private final AppUserController controller = new AppUserController(users, roles);

    @BeforeEach
    void callerIsDisabled() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Your account is disabled"))
                .when(users).requireActive(self);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                Jwt.withTokenValue("t").header("alg", "none").claim("uid", self.toString())
                        .claim("roles", List.of(role)).build()));
    }

    private static void assertForbidden(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_HR"})
    void cannotReactivateOrPromoteItself(String role) {
        loginAs(role);
        AppUserDto reactivate = new AppUserDto();
        reactivate.setId(self);
        reactivate.setActive(true);

        assertForbidden(() -> controller.enableUser(self));
        assertForbidden(() -> controller.update(reactivate));
        assertForbidden(() -> controller.assignRole(self, "MANAGER"));

        verify(users, never()).enableUser(any());
        verify(users, never()).updateUser(any(), anyBoolean());
        verify(users, never()).assignRoleToUser(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_ADMIN", "ROLE_HR"})
    void cannotManageOtherAccountsEither(String role) {
        loginAs(role);
        UUID other = UUID.randomUUID();

        assertForbidden(() -> controller.createUser(new CreateUserRequest("Alt", "alt@erp.test", "alt-password")));
        assertForbidden(() -> controller.enableUser(other));
        assertForbidden(() -> controller.disableUser(other));
        assertForbidden(() -> controller.assignRole(other, "HR"));
        assertForbidden(() -> controller.removeRole(other, UUID.randomUUID()));
        assertForbidden(() -> controller.delete(other));

        verify(users, never()).createUser(any(), any(), any());
        verify(users, never()).enableUser(any());
        verify(users, never()).disableUser(any());
        verify(users, never()).assignRoleToUser(any(), any());
        verify(users, never()).removeRoleFromUser(any(), any());
        verify(users, never()).deleteUser(any());
    }
}
