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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
        adminCaller = new Caller(users.findByEmail("admin@erp.test").orElseThrow().getId(), true, true);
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
        Future<MockHttpServletResponse> response = new TransactionTemplate(transactions).execute(status -> {
            change.run();
            Future<MockHttpServletResponse> pending = pool.submit(request);
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(20)).until(() -> {
                assertThat(pending).as("request must wait for the uncommitted change").isNotDone();
                return jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
                        + "and wait_event_type = 'Lock'", Integer.class) > 0;
            });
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
