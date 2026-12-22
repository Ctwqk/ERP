package com.example.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.example.auth.ContainersConfig;
import com.example.auth.domain.AppRole;
import com.example.auth.domain.AppRole.RoleName;
import com.example.auth.domain.AppUser;
import com.example.auth.repository.AppRoleRepository;
import com.example.auth.repository.AppUserRepository;
import com.example.auth.security.Caller;
import com.example.auth.service.AppUserService;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Account changes that overlap. The controlled tests keep one transaction open, wait until PostgreSQL reports that the
 * other request is blocked by it, and only then commit. Same configuration as AuthFlowIT to share its context.
 */
@SpringBootTest(properties = {
        "erp.bootstrap.admin.email=admin@erp.test",
        "erp.bootstrap.admin.password=admin-test-password"
})
@AutoConfigureMockMvc
@Import(ContainersConfig.class)
class AccountConcurrencyIT {

    private static final String PASSWORD = "some-password-1";

    @Autowired MockMvc mvc;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppUserRepository users;
    @Autowired AppRoleRepository roles;
    @Autowired PasswordEncoder encoder;
    @Autowired AppUserService service;
    @Autowired PlatformTransactionManager transactions;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private String admin;
    private Caller adminCaller;

    @BeforeEach
    void setUp() throws Exception {
        admin = tokenOf(login("admin@erp.test", "admin-test-password"));
        adminCaller = new Caller(users.findByEmail("admin@erp.test").orElseThrow().getId(), true, false);
    }

    @AfterEach
    void tearDown() throws Exception {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        if (roles.findByName(RoleName.FINANCE).isEmpty()) {
            roles.save(new AppRole(RoleName.FINANCE)); // other tests expect all roles
        }
    }

    private record Account(UUID id, String email) {
    }

    private Account account(RoleName... granted) {
        AppUser user = users.save(new AppUser("Test", UUID.randomUUID() + "@erp.test", encoder.encode(PASSWORD)));
        for (RoleName name : granted) {
            grant(user.getId(), name);
        }
        return new Account(user.getId(), user.getEmail());
    }

    private void grant(UUID userId, RoleName name) {
        jdbc.update("insert into app_user_roles (user_id, role_id) select ?, id from app_roles where name = ?",
                userId, name.name());
    }

    private MockHttpServletResponse send(String token, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + token)).andReturn().getResponse();
    }

    private MockHttpServletResponse login(String email, String password) throws Exception {
        return mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andReturn().getResponse();
    }

    private static String tokenOf(MockHttpServletResponse login) throws Exception {
        assertThat(login.getStatus()).isEqualTo(200);
        return JsonPath.read(login.getContentAsString(), "$.accessToken");
    }

    private int me(String token) throws Exception {
        return send(token, get("/api/users/me")).getStatus();
    }

    private boolean active(Account account) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select active from app_user where id = ?", Boolean.class,
                account.id()));
    }

    /** Runs the change, starts the request, commits once the request is blocked by the change; returns the response. */
    private MockHttpServletResponse sendWhileUncommitted(Runnable change, Callable<MockHttpServletResponse> request)
            throws Exception {
        return sendWhileUncommitted(change, request, () -> { });
    }

    /** @param whileBlocked runs in the same transaction as the change, after the request got blocked by the change */
    private MockHttpServletResponse sendWhileUncommitted(Runnable change, Callable<MockHttpServletResponse> request,
            Runnable whileBlocked) throws Exception {
        Future<MockHttpServletResponse> response = new TransactionTemplate(transactions).execute(status -> {
            change.run();
            Future<MockHttpServletResponse> pending = pool.submit(request);
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(20)).until(() -> {
                assertThat(pending).as("request must wait for the uncommitted change").isNotDone();
                return jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
                        + "and wait_event_type = 'Lock'", Integer.class) > 0;
            });
            whileBlocked.run();
            return pending;
        });
        return response.get(20, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"enable", "update"})
    void managerWhoIsBeingDisabledCannotReactivateItself(String action) throws Exception {
        Account jack = account(RoleName.HR);
        String token = tokenOf(login(jack.email(), PASSWORD));
        MockHttpServletRequestBuilder request = action.equals("enable")
                ? post("/api/users/enableUser").param("userId", jack.id().toString())
                : put("/api/users").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"%s\",\"name\":\"Jack\",\"active\":true}".formatted(jack.id()));

        // Only the database row: the token still passes validation, as if the request had arrived a moment earlier.
        MockHttpServletResponse response = sendWhileUncommitted(
                () -> jdbc.update("update app_user set active = false where id = ?", jack.id()),
                () -> send(token, request));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(active(jack)).isFalse();
    }

    @Test
    void ordinaryUserWhoIsBeingDisabledDoesNotUndoItByChangingNameOrPassword() throws Exception {
        for (MockHttpServletRequestBuilder request : List.of(
                put("/api/users"),
                post("/api/users/change-password"))) {
            Account kim = account(RoleName.USER);
            String token = tokenOf(login(kim.email(), PASSWORD));
            request.contentType(MediaType.APPLICATION_JSON).content(
                    "{\"id\":\"%s\",\"name\":\"Kim\",\"oldPassword\":\"%s\",\"newPassword\":\"new-password-1\"}"
                            .formatted(kim.id(), PASSWORD));

            MockHttpServletResponse response = sendWhileUncommitted(
                    () -> jdbc.update("update app_user set active = false where id = ?", kim.id()),
                    () -> send(token, request));

            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(active(kim)).isFalse();
        }
    }

    private MockHttpServletRequestBuilder privileged(String action, Account self, Account other) {
        String finance = roles.findByName(RoleName.FINANCE).orElseThrow().getId().toString();
        String user = roles.findByName(RoleName.USER).orElseThrow().getId().toString();
        return switch (action) {
            case "grant itself ADMIN" -> post("/api/users/assign-role").param("userId", self.id().toString())
                    .param("roleName", "ADMIN");
            case "grant itself HR" -> post("/api/users/assign-role").param("userId", self.id().toString())
                    .param("roleName", "HR");
            case "grant ADMIN" -> post("/api/users/assign-role").param("userId", other.id().toString())
                    .param("roleName", "ADMIN");
            case "remove role" -> post("/api/users/remove-role").param("userId", other.id().toString())
                    .param("roleId", user);
            case "delete role" -> delete("/api/roles/{id}", finance);
            case "delete user" -> delete("/api/users/{id}", other.id());
            case "disable" -> post("/api/users/disableUser").param("userId", other.id().toString());
            case "enable" -> post("/api/users/enableUser").param("userId", other.id().toString());
            case "update" -> put("/api/users").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"id\":\"%s\",\"name\":\"changed\",\"active\":false}".formatted(other.id()));
            case "create" -> post("/api/users/createUser").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"New\",\"email\":\"new-%s\",\"password\":\"new-password-1\"}"
                            .formatted(other.email()));
            case "list" -> get("/api/users");
            case "get by email" -> get("/api/users/by-email").param("email", other.email());
            default -> throw new IllegalArgumentException(action);
        };
    }

    private UUID idOf(RoleName name) {
        return roles.findByName(name).orElseThrow().getId();
    }

    private List<String> rolesOf(Account account) {
        return jdbc.queryForList("select r.name from app_user_roles ur join app_roles r on r.id = ur.role_id "
                + "where ur.user_id = ? order by r.name", String.class, account.id());
    }

    /**
     * Administrator A's request has passed token validation and the role check of the controller and waits for A's
     * account, which another administrator has locked and now takes the ADMIN role from.
     */
    @ParameterizedTest
    @ValueSource(strings = {"grant itself ADMIN", "grant itself HR", "grant ADMIN", "remove role", "delete role",
            "delete user", "disable", "enable", "update", "create", "list", "get by email"})
    void requestThatWaitsWhileItsAdministratorIsDemotedIsRejected(String action) throws Exception {
        Account a = account(RoleName.USER, RoleName.ADMIN);
        Account b = account(RoleName.ADMIN);
        Account other = account(RoleName.USER);
        String token = tokenOf(login(a.email(), PASSWORD));
        UUID adminRole = roles.findByName(RoleName.ADMIN).orElseThrow().getId();
        MockHttpServletRequestBuilder request = privileged(action, a, other);
        long accounts = users.count();

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> jdbc.queryForList("select id from app_user where id = ? for update", a.id()),
                () -> send(token, request),
                () -> service.removeRoleFromUser(new Caller(b.id(), true, false), a.id(), adminRole));

        assertThat(response.getStatus()).isEqualTo(403); // 401 would mean that it had not passed token validation
        assertThat(response.getContentAsString())
                .containsAnyOf("Only ADMIN", "You can only edit your own account").doesNotContain(other.email());
        assertThat(rolesOf(a)).containsExactly("USER");
        assertThat(rolesOf(other)).containsExactly("USER");
        assertThat(active(other)).isTrue();
        assertThat(users.findById(other.id()).orElseThrow().getName()).isEqualTo("Test");
        assertThat(users.count()).isEqualTo(accounts);
        assertThat(roles.findByName(RoleName.FINANCE)).isPresent();
        assertThat(redis.hasKey("jwt:valid_from:" + other.id())).isFalse();
        assertThat(me(token)).isEqualTo(401);
    }

    /** The token was issued before the grant, and the request reads the caller's roles only after the grant. */
    @ParameterizedTest
    @CsvSource({"USER, HR, update", "HR, ADMIN, grant ADMIN"})
    void requestThatWaitsWhileItsCallerIsPromotedDoesNotGetTheNewRole(RoleName before, RoleName granted, String action)
            throws Exception {
        Account a = account(before);
        Account other = account(RoleName.USER);
        String token = tokenOf(login(a.email(), PASSWORD));
        UUID role = roles.findByName(granted).orElseThrow().getId();

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> service.assignRoleToUser(adminCaller, a.id(), role),
                () -> send(token, privileged(action, a, other)));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(rolesOf(a)).containsExactlyInAnyOrder(before.name(), granted.name());
        assertThat(rolesOf(other)).containsExactly("USER");
        assertThat(active(other)).isTrue();
        assertThat(send(tokenOf(login(a.email(), PASSWORD)), privileged(action, a, other)).getStatus()).isEqualTo(200);
    }

    /**
     * The caller's roles change while the request waits for the caller's account. ADMIN and HR may both do these things,
     * but one of them in the token and only the other one in the database is no role in common.
     */
    @ParameterizedTest
    @CsvSource({
            "HR, HR, ADMIN, update, 403", "HR, HR, ADMIN, disable, 403", "HR, HR, ADMIN, list, 403",
            "ADMIN, ADMIN, HR, update, 403", "ADMIN, ADMIN, HR, disable, 403", "ADMIN, ADMIN, HR, list, 403",
            "HR, , ADMIN, update, 200", "HR, , ADMIN, list, 200", // HR is still in both
            "ADMIN HR, ADMIN, , update, 200", "ADMIN HR, ADMIN, , list, 200",
            "ADMIN HR, HR, , update, 200", "ADMIN HR, HR, , list, 200"})
    void requestThatWaitsWhileItsCallersRolesChangeNeedsARoleThatStayed(String before, RoleName removed,
            RoleName granted, String action, int status) throws Exception {
        Account a = account(Stream.of(before.split(" ")).map(RoleName::valueOf).toArray(RoleName[]::new));
        Account other = account(RoleName.USER);
        String token = tokenOf(login(a.email(), PASSWORD));

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> jdbc.queryForList("select id from app_user where id = ? for update", a.id()),
                () -> send(token, privileged(action, a, other)),
                () -> {
                    if (removed != null) {
                        service.removeRoleFromUser(adminCaller, a.id(), idOf(removed));
                    }
                    if (granted != null) {
                        service.assignRoleToUser(adminCaller, a.id(), idOf(granted));
                    }
                });

        assertThat(response.getStatus()).isEqualTo(status);
        boolean changed = status == 200 && !action.equals("list");
        assertThat(active(other)).isEqualTo(!changed);
        assertThat(users.findById(other.id()).orElseThrow().getName()).isEqualTo(changed ? "changed" : "Test");
    }

    /** The same requests succeed if the administrator keeps the role, so it is the demotion that rejects them. */
    @ParameterizedTest
    @ValueSource(strings = {"grant itself ADMIN", "delete role", "list"})
    void requestThatWaitsForAnUnrelatedChangeSucceeds(String action) throws Exception {
        Account a = account(RoleName.ADMIN);
        String token = tokenOf(login(a.email(), PASSWORD));
        MockHttpServletRequestBuilder request = privileged(action, a, a);

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> jdbc.update("update app_user set name = 'Ada' where id = ?", a.id()), () -> send(token, request));

        assertThat(response.getStatus()).isIn(200, 204);
        assertThat(rolesOf(a)).containsExactly("ADMIN");
    }

    @RepeatedTest(10)
    void whenTwoAdministratorsDisableEachOtherOnlyOneSucceeds() throws Exception {
        Account a = account(RoleName.ADMIN);
        Account b = account(RoleName.ADMIN);
        String tokenA = tokenOf(login(a.email(), PASSWORD));
        String tokenB = tokenOf(login(b.email(), PASSWORD));
        CyclicBarrier start = new CyclicBarrier(2);

        Future<Integer> first = pool.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            return send(tokenA, post("/api/users/disableUser").param("userId", b.id().toString())).getStatus();
        });
        Future<Integer> second = pool.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            return send(tokenB, post("/api/users/disableUser").param("userId", a.id().toString())).getStatus();
        });

        List<Integer> statuses = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        assertThat(statuses).containsOnlyOnce(200).allMatch(s -> List.of(200, 401, 403).contains(s)); // no deadlock
        assertThat(active(a)).isNotEqualTo(active(b));
    }

    @Test
    void loginCannotGetATokenFromTheStateBeforeAnUncommittedRevocation() throws Exception {
        Account lea = account(RoleName.USER);
        assertThat(sendWhileUncommitted(() -> service.disableUser(adminCaller, lea.id()),
                () -> login(lea.email(), PASSWORD)).getStatus()).isEqualTo(403);

        Account max = account(RoleName.USER);
        Caller self = new Caller(max.id(), false, false);
        assertThat(sendWhileUncommitted(() -> service.changePassword(self, PASSWORD, "new-password-1"),
                () -> login(max.email(), PASSWORD)).getStatus()).isEqualTo(401);
        assertThat(me(tokenOf(login(max.email(), "new-password-1")))).isEqualTo(200);

        Account ned = account(RoleName.USER, RoleName.HR);
        UUID hr = roles.findByName(RoleName.HR).orElseThrow().getId();
        String withoutRole = tokenOf(sendWhileUncommitted(
                () -> service.removeRoleFromUser(adminCaller, ned.id(), hr), () -> login(ned.email(), PASSWORD)));
        assertThat(send(withoutRole, get("/api/users")).getStatus()).isEqualTo(403); // valid, but not HR any more
    }

    @Test
    void deletingARoleAlsoRevokesAGrantThatWasNotCommittedYet() throws Exception {
        Account olga = account(RoleName.USER);
        String token = tokenOf(login(olga.email(), PASSWORD));
        UUID finance = roles.findByName(RoleName.FINANCE).orElseThrow().getId();

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> service.assignRoleToUser(adminCaller, olga.id(), finance),
                () -> send(admin, delete("/api/roles/{id}", finance)));

        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(redis.hasKey("jwt:valid_from:" + olga.id())).isTrue();
        assertThat(me(token)).isEqualTo(401);
    }

    @Test
    void roleCannotBeGrantedWhileItIsBeingDeleted() throws Exception {
        Account pia = account(RoleName.USER);
        UUID finance = roles.findByName(RoleName.FINANCE).orElseThrow().getId();

        MockHttpServletResponse response = sendWhileUncommitted(
                () -> roles.delete(roles.findByIdForUpdate(finance).orElseThrow()),
                () -> send(admin, post("/api/users/assign-role").param("userId", pia.id().toString())
                        .param("roleName", "FINANCE")));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(*) from app_user_roles where user_id = ?", Integer.class, pia.id()))
                .isEqualTo(1);
    }

    @RepeatedTest(5)
    void noTokenWithADeletedRoleSurvivesAConcurrentGrantAndLogin() throws Exception {
        Account quin = account(RoleName.USER);
        if (roles.findByName(RoleName.FINANCE).isEmpty()) {
            roles.save(new AppRole(RoleName.FINANCE));
        }
        UUID finance = roles.findByName(RoleName.FINANCE).orElseThrow().getId();
        CyclicBarrier start = new CyclicBarrier(2);

        Future<MockHttpServletResponse> granted = pool.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            int status = send(admin, post("/api/users/assign-role").param("userId", quin.id().toString())
                    .param("roleName", "FINANCE")).getStatus();
            assertThat(status).isIn(200, 404);
            return login(quin.email(), PASSWORD);
        });
        Future<Integer> deleted = pool.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            return send(admin, delete("/api/roles/{id}", finance)).getStatus();
        });

        String token = tokenOf(granted.get(20, TimeUnit.SECONDS));
        assertThat(deleted.get(20, TimeUnit.SECONDS)).isEqualTo(204);
        List<String> tokenRoles = com.nimbusds.jwt.SignedJWT.parse(token).getJWTClaimsSet().getStringListClaim("roles");
        assertThat(me(token)).isEqualTo(tokenRoles.contains("ROLE_FINANCE") ? 401 : 200);
    }
}
