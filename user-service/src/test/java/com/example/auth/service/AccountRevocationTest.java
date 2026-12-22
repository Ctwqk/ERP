package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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
    private final AppRole hr = new AppRole(RoleName.HR);
    private AppUser user;
    private AppUserServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AppUserServiceImpl(users, userRoles, encoder, roles, tokens);
        user = new AppUser("Hannah", "hr@erp.test", encoder.encode("old-password"));
        user.setId(id);
        hr.setId(UUID.randomUUID());
        user.addUserRole(new AppUserRole(user, hr));
        lenient().when(users.findById(id)).thenReturn(Optional.of(user));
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
        service.disableUser(id);

        assertThat(user.getActive()).isFalse();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void disablingThroughAnUpdateRevokesButOtherUpdatesDoNot() {
        service.updateUser(patch(null), true);
        service.updateUser(patch(true), true);
        service.updateUser(patch(false), false); // not allowed to change the flag, so it stays active
        assertThat(user.getActive()).isTrue();
        verifyNoInteractions(tokens);

        service.updateUser(patch(false), true);
        assertThat(user.getActive()).isFalse();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void deletingRevokes() {
        service.deleteUser(id);

        verify(users).delete(user);
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void removingARoleRevokesOnlyWhenTheUserHadIt() {
        assertThatThrownBy(() -> service.removeRoleFromUser(id, UUID.randomUUID()))
                .satisfies(t -> assertStatus(t, HttpStatus.NOT_FOUND));
        verifyNoInteractions(tokens);

        service.removeRoleFromUser(id, hr.getId());
        assertThat(user.getRoles()).isEmpty();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void changingThePasswordRevokesOnlyWhenTheOldOneIsCorrect() {
        assertThatThrownBy(() -> service.changePassword(id, "wrong", "new-password"))
                .satisfies(t -> assertStatus(t, HttpStatus.BAD_REQUEST));
        verifyNoInteractions(tokens);

        service.changePassword(id, "old-password", "new-password");
        assertThat(encoder.matches("new-password", user.getPasswordHash())).isTrue();
        verify(tokens).revokeUserTokens(id);
    }

    @Test
    void enablingAndGrantingRolesDoNotRevoke() {
        AppRole sale = new AppRole(RoleName.SALE);
        sale.setId(UUID.randomUUID());
        when(roles.findById(sale.getId())).thenReturn(Optional.of(sale));

        service.enableUser(id);
        service.assignRoleToUser(id, sale.getId());

        verifyNoInteractions(tokens);
    }

    @Test
    void deletingARoleRevokesTheTokensOfEveryoneWhoHadIt() {
        AppUser other = new AppUser("Otto", "otto@erp.test", "x");
        other.setId(UUID.randomUUID());
        when(roles.existsById(hr.getId())).thenReturn(true);
        when(userRoles.findAllByRoleId(hr.getId()))
                .thenReturn(List.of(user.getUserRoles().get(0), new AppUserRole(other, hr)));

        new AppRoleServiceImpl(roles, userRoles, tokens).deleteRole(hr.getId());

        verify(roles).deleteById(hr.getId());
        verify(tokens).revokeUserTokens(id);
        verify(tokens).revokeUserTokens(other.getId());
        verifyNoMoreInteractions(tokens);
    }

    @Test
    void requireActiveRejectsDisabledAndDeletedAccounts() {
        assertThatCode(() -> service.requireActive(id)).doesNotThrowAnyException();

        user.setActive(false);
        assertThatThrownBy(() -> service.requireActive(id)).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));

        when(users.findById(id)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.requireActive(id)).satisfies(t -> assertStatus(t, HttpStatus.FORBIDDEN));
    }
}
