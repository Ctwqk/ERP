package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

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
import java.util.Optional;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

/** Which account changes revoke the tokens issued so far. */
@ExtendWith(MockitoExtension.class)
class AccountRevocationTest {

    @Mock AppUserRepository users;
    @Mock AppUserRoleRepository userRoles;
    @Mock AppRoleRepository roles;
    @Mock JwtBlacklistService tokens;

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final UUID id = UUID.randomUUID();
    private final Caller admin = new Caller(UUID.randomUUID(), true, false);
    private final Caller self = new Caller(id, false, true);
    private final AppRole hr = new AppRole(RoleName.HR);
    private final AppUser administrator = new AppUser("Ada", "admin@erp.test", "x");
    private AppUser user;
    private AppUserServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AppUserServiceImpl(users, userRoles, encoder, roles, new AccountLocks(users), tokens);
        user = new AppUser("Hannah", "hr@erp.test", encoder.encode("old-password"));
        user.setId(id);
        hr.setId(UUID.randomUUID());
        user.addUserRole(new AppUserRole(user, hr));
        administrator.setId(admin.id());
        administrator.addUserRole(new AppUserRole(administrator, new AppRole(RoleName.ADMIN)));
        lenient().when(users.findByIdForUpdate(id)).thenReturn(Optional.of(user));
        lenient().when(users.findByIdForUpdate(admin.id())).thenReturn(Optional.of(administrator));
    }

    private AppUserDto patch(Boolean active) {
        AppUserDto dto = new AppUserDto();
        dto.setId(id);
        dto.setName("Hannah H.");
        dto.setActive(active);
        return dto;
    }

    private static void assertStatus(Throwable t, HttpStatus status) {
        assertThat(t).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(status));
    }

    @Test
    void disablingRevokes() {
        service.disableUser(admin, id);

        assertThat(user.getActive()).isFalse();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void disablingThroughAnUpdateRevokesButOtherUpdatesDoNot() {
        service.updateUser(admin, patch(null));
        service.updateUser(admin, patch(true));
        user.getUserRoles().clear();
        service.updateUser(self, patch(false)); // not a manager, so the flag stays as it is
        assertThat(user.getActive()).isTrue();
        verifyNoInteractions(tokens);

        service.updateUser(admin, patch(false));
        assertThat(user.getActive()).isFalse();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void deletingRevokes() {
        service.deleteUser(admin, id);

        verify(users).delete(user);
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void removingARoleRevokesOnlyWhenTheUserHadIt() {
        assertThatThrownBy(() -> service.removeRoleFromUser(admin, id, UUID.randomUUID()))
                .satisfies(t -> assertStatus(t, HttpStatus.NOT_FOUND));
        verifyNoInteractions(tokens);

        service.removeRoleFromUser(admin, id, hr.getId());
        assertThat(user.getRoles()).isEmpty();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void changingThePasswordRevokesOnlyWhenTheOldOneIsCorrect() {
        assertThatThrownBy(() -> service.changePassword(self, "wrong", "new-password"))
                .satisfies(t -> assertStatus(t, HttpStatus.BAD_REQUEST));
        verifyNoInteractions(tokens);

        service.changePassword(self, "old-password", "new-password");
        assertThat(encoder.matches("new-password", user.getPasswordHash())).isTrue();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void enablingAndGrantingRolesDoNotRevoke() {
        AppRole sale = new AppRole(RoleName.SALE);
        sale.setId(UUID.randomUUID());
        when(roles.findByIdForUpdate(sale.getId())).thenReturn(Optional.of(sale));

        service.enableUser(admin, id);
        service.assignRoleToUser(admin, id, sale.getId());

        verifyNoInteractions(tokens);
    }

    @Test
    void deletingARoleRevokesTheTokensOfEveryoneWhoHadIt() {
        UUID other = UUID.randomUUID();
        when(roles.findByIdForUpdate(hr.getId())).thenReturn(Optional.of(hr));
        when(userRoles.findUserIdsByRoleId(hr.getId())).thenReturn(List.of(id, other));

        new AppRoleServiceImpl(roles, userRoles, new AccountLocks(users), tokens).deleteRole(admin, hr.getId());

        // the role is locked before its holders are read, so no grant can slip in between
        InOrder order = inOrder(roles, userRoles);
        order.verify(roles).findByIdForUpdate(hr.getId());
        order.verify(userRoles).findUserIdsByRoleId(hr.getId());
        order.verify(roles).delete(hr);
        verify(tokens).revokeUserTokens(id);
        verify(tokens).revokeUserTokens(other);
        verifyNoMoreInteractions(tokens);
    }

    @Test
    void failingRevocationFailsTheChangeSoThatItIsRolledBack() {
        doThrow(new RedisConnectionFailureException("down")).when(tokens).revokeUserTokens(id);

        assertThatThrownBy(() -> service.disableUser(admin, id)).isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    void accountsAreLockedInTheSameOrderWhoeverIsTheCaller() {
        UUID low = new UUID(1, 1);
        UUID middle = new UUID(2, 1);
        UUID high = new UUID(3, 1);
        when(users.findByIdForUpdate(any())).thenReturn(Optional.of(user));
        AccountLocks locks = new AccountLocks(users);

        locks.lock(new Caller(high, false, false), List.of(middle, low));
        locks.lock(new Caller(low, false, false), List.of(high, middle));

        InOrder order = inOrder(users);
        for (int i = 0; i < 2; i++) {
            order.verify(users).findByIdForUpdate(low);
            order.verify(users).findByIdForUpdate(middle);
            order.verify(users).findByIdForUpdate(high);
        }
    }

    @Test
    void hrCannotManageAdministratorsOrGrantAdmin() {
        AppRole adminRole = new AppRole(RoleName.ADMIN);
        adminRole.setId(UUID.randomUUID());
        AppUser other = new AppUser("Hugo", "hugo@erp.test", "x");
        other.setId(UUID.randomUUID());
        other.addUserRole(new AppUserRole(other, hr));
        Caller hrCaller = new Caller(other.getId(), false, true);
        when(users.findByIdForUpdate(other.getId())).thenReturn(Optional.of(other));
        when(roles.findByIdForUpdate(adminRole.getId())).thenReturn(Optional.of(adminRole));

        assertThatThrownBy(() -> service.assignRoleToUser(hrCaller, id, adminRole.getId()))
                .satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        user.addUserRole(new AppUserRole(user, adminRole));
        assertThatThrownBy(() -> service.disableUser(hrCaller, id)).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.updateUser(hrCaller, patch(false)))
                .satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        assertThat(user.getActive()).isTrue();
        verifyNoInteractions(tokens);
    }

    @Test
    void swappingAdminAndHrLeavesNoRoleInCommonSoTheOldTokenAllowsNothing() {
        AppRole sale = new AppRole(RoleName.SALE);
        sale.setId(UUID.randomUUID());
        when(roles.findByIdForUpdate(sale.getId())).thenReturn(Optional.of(sale));
        when(roles.findByNameForShare(RoleName.USER)).thenReturn(Optional.of(new AppRole(RoleName.USER)));
        lenient().when(users.findByIdForShare(admin.id())).thenReturn(Optional.of(administrator));
        lenient().when(users.findByIdForShare(id)).thenReturn(Optional.of(user));
        UUID target = UUID.randomUUID();
        AppUser other = new AppUser("Otto", "otto@erp.test", "x");
        other.setId(target);
        lenient().when(users.findByIdForUpdate(target)).thenReturn(Optional.of(other));
        AppUserDto change = patch(false);
        change.setId(target);

        for (Caller swapped : List.of(
                new Caller(admin.id(), false, true),    // token {HR}, database {ADMIN}
                new Caller(id, true, false))) {         // token {ADMIN}, database {HR}
            for (ThrowingCallable call : List.<ThrowingCallable>of(
                    () -> service.createUser(swapped, "New", "new@erp.test", "new-password"),
                    () -> service.getUserByEmail(swapped, "otto@erp.test"),
                    () -> service.searchUsers(swapped, null, null, Pageable.unpaged()),
                    () -> service.updateUser(swapped, change),
                    () -> service.disableUser(swapped, target),
                    () -> service.enableUser(swapped, target),
                    () -> service.assignRoleToUser(swapped, target, sale.getId()),
                    () -> service.removeRoleFromUser(swapped, target, sale.getId()),
                    () -> service.deleteUser(swapped, target))) {
                assertThatThrownBy(call).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
            }
            AppUserDto deactivateSelf = patch(false);
            deactivateSelf.setId(swapped.id());
            service.updateUser(swapped, deactivateSelf); // like any user: the name, but not the flag
        }
        assertThat(List.of(user, administrator, other)).allMatch(AppUser::getActive);
        assertThat(other.getName()).isEqualTo("Otto");
        assertThat(other.getRoles()).isEmpty();
        verify(users, never()).save(any());
        verify(users, never()).delete(any());
        verifyNoInteractions(tokens);
    }

    @Test
    void onlyRolesInBothTheTokenAndTheDatabaseCount() {
        AccountLocks locks = new AccountLocks(users);
        for (int bits = 0; bits < 16; bits++) {
            boolean tokenAdmin = (bits & 1) != 0;
            boolean tokenHr = (bits & 2) != 0;
            boolean dbAdmin = (bits & 4) != 0;
            boolean dbHr = (bits & 8) != 0;
            user.getUserRoles().clear();
            if (dbAdmin) {
                user.addUserRole(new AppUserRole(user, new AppRole(RoleName.ADMIN)));
            }
            if (dbHr) {
                user.addUserRole(new AppUserRole(user, hr));
            }

            AccountLocks.LockedAccounts locked = locks.lock(new Caller(id, tokenAdmin, tokenHr), List.of());

            String held = "token ADMIN=%s HR=%s, database ADMIN=%s HR=%s"
                    .formatted(tokenAdmin, tokenHr, dbAdmin, dbHr);
            assertThat(locked.callerIsAdmin()).as(held).isEqualTo(tokenAdmin && dbAdmin);
            assertThat(locked.callerIsManager()).as(held).isEqualTo(tokenAdmin && dbAdmin || tokenHr && dbHr);
        }
    }

    @Test
    void tokenFromBeforeThePromotionToAdminOnlyAllowsWhatHrMayDo() {
        AppRole adminRole = new AppRole(RoleName.ADMIN);
        adminRole.setId(UUID.randomUUID());
        when(roles.findByIdForUpdate(adminRole.getId())).thenReturn(Optional.of(adminRole));
        administrator.addUserRole(new AppUserRole(administrator, hr));
        Caller hrToken = new Caller(admin.id(), false, true); // the account got ADMIN since then, and kept HR

        assertThatThrownBy(() -> service.assignRoleToUser(hrToken, id, adminRole.getId()))
                .satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.deleteUser(hrToken, id)).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        AppUserDto deactivateSelf = patch(false);
        deactivateSelf.setId(admin.id());
        service.updateUser(hrToken, deactivateSelf);
        assertThat(administrator.getActive()).isTrue(); // it is an ADMIN account, so HR cannot change the flag
        assertThat(service.updateUser(hrToken, patch(true)).getName()).isEqualTo("Hannah H.");

        service.assignRoleToUser(admin, id, adminRole.getId());
        for (ThrowingCallable call : List.<ThrowingCallable>of(
                () -> service.updateUser(hrToken, patch(false)),
                () -> service.disableUser(hrToken, id),
                () -> service.enableUser(hrToken, id),
                () -> service.assignRoleToUser(hrToken, id, adminRole.getId()),
                () -> service.removeRoleFromUser(hrToken, id, adminRole.getId()))) {
            assertThatThrownBy(call).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
        }
        assertThat(user.getActive()).isTrue();
        assertThat(user.getRoles()).containsExactly("HR", "ADMIN");
        verifyNoInteractions(tokens);

        service.disableUser(admin, id);
        assertThat(user.getActive()).isFalse();
    }
}
