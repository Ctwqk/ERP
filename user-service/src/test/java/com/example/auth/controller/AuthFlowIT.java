package com.example.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.auth.ContainersConfig;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.SignedJWT;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** End-to-end auth behaviour on PostgreSQL + Redis: bootstrap admin, login, JWKS, role rules, logout, revocation. */
@SpringBootTest(properties = {
        "erp.bootstrap.admin.email=admin@erp.test",
        "erp.bootstrap.admin.password=admin-test-password"
})
@AutoConfigureMockMvc
@Import(ContainersConfig.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthFlowIT {

    private static final String ADMIN_PASSWORD = "admin-test-password";

    @Autowired MockMvc mvc;
    @Autowired StringRedisTemplate redis;

    private ResultActions login(String email, String password) throws Exception {
        return mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)));
    }

    private String token(String email, String password) throws Exception {
        String body = login(email, password).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private String createUser(String adminToken, String name, String email, String password) throws Exception {
        String body = mvc.perform(post("/api/users/createUser").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"email\":\"%s\",\"password\":\"%s\"}".formatted(name, email, password)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roles[0]").value("USER"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    @Test
    @Order(1)
    void loginIssuesRs256TokenVerifiableWithPublishedJwks() throws Exception {
        String token = token("admin@erp.test", ADMIN_PASSWORD);

        String jwks = mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        SignedJWT jwt = SignedJWT.parse(token);
        var key = JWKSet.parse(jwks).getKeyByKeyId(jwt.getHeader().getKeyID());
        assertThat(key).isNotNull();
        assertThat(jwt.verify(new com.nimbusds.jose.crypto.RSASSAVerifier(key.toRSAKey()))).isTrue();
        assertThat(jwt.getJWTClaimsSet().getStringListClaim("roles")).contains("ROLE_ADMIN");
        assertThat(jwt.getJWTClaimsSet().getSubject()).isEqualTo("admin@erp.test");
    }

    @Test
    @Order(2)
    void badCredentialsAndMissingTokenAreRejectedUniformly() throws Exception {
        login("admin@erp.test", "wrong").andExpect(status().isUnauthorized());
        login("nobody@erp.test", "whatever").andExpect(status().isUnauthorized());
        login("", "").andExpect(status().isBadRequest());
        mvc.perform(get("/api/users/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users/me").header("Authorization", "Bearer not.a.jwt")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    @Order(3)
    void adminManagesUsersAndRolesWhileOrdinaryUsersCannot() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String carolId = createUser(admin, "Carol", "carol@erp.test", "carol-password");
        String carol = token("carol@erp.test", "carol-password");

        // duplicate e-mail
        mvc.perform(post("/api/users/createUser").header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Carol2\",\"email\":\"carol@erp.test\",\"password\":\"carol-password\"}"))
                .andExpect(status().isConflict());
        // weak password
        mvc.perform(post("/api/users/createUser").header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"D\",\"email\":\"d@erp.test\",\"password\":\"short\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(carol)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("carol@erp.test"));
        mvc.perform(get("/api/users/{id}", carolId).header("Authorization", bearer(carol))).andExpect(status().isOk());
        mvc.perform(get("/api/users").header("Authorization", bearer(carol))).andExpect(status().isForbidden());
        mvc.perform(post("/api/users/createUser").header("Authorization", bearer(carol))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"E\",\"email\":\"e@erp.test\",\"password\":\"e-password-1\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/roles/{id}", UUID.randomUUID()).header("Authorization", bearer(carol)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/roles").header("Authorization", bearer(carol)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(8));

        mvc.perform(get("/api/users").param("keyword", "carol").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/users").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        // a user may edit themselves (but cannot flip their own active flag); not other people
        mvc.perform(put("/api/users").header("Authorization", bearer(carol)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"%s\",\"name\":\"Carol C.\",\"active\":false}".formatted(carolId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Carol C."))
                .andExpect(jsonPath("$.active").value(true));
        String adminId = JsonPath.read(mvc.perform(get("/api/users/me").header("Authorization", bearer(admin)))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mvc.perform(put("/api/users").header("Authorization", bearer(carol)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"%s\",\"name\":\"hacked\"}".formatted(adminId)))
                .andExpect(status().isForbidden());
    }

    @Test
    @Order(4)
    void hrCanManageAccountsButNotAdministrators() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String hrId = createUser(admin, "Hannah", "hr@erp.test", "hannah-password");
        String bobId = createUser(admin, "Bob", "bob@erp.test", "bob-password-1");
        mvc.perform(post("/api/users/assign-role").param("userId", hrId).param("roleName", "hr")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk());

        // roles are read from the token at login, so log in again after the grant
        String hr = token("hr@erp.test", "hannah-password");
        String adminId = JsonPath.read(mvc.perform(get("/api/users/me").header("Authorization", bearer(admin)))
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/users").header("Authorization", bearer(hr))).andExpect(status().isOk());
        mvc.perform(post("/api/users/assign-role").param("userId", bobId).param("roleName", "SALE")
                        .header("Authorization", bearer(hr)))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/{id}", bobId).header("Authorization", bearer(hr)))
                .andExpect(jsonPath("$.roles.length()").value(2));

        mvc.perform(post("/api/users/assign-role").param("userId", bobId).param("roleName", "ADMIN")
                        .header("Authorization", bearer(hr)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/users/disableUser").param("userId", adminId).header("Authorization", bearer(hr)))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/users/{id}", bobId).header("Authorization", bearer(hr)))
                .andExpect(status().isForbidden());

        // disabling a user stops them logging in
        mvc.perform(post("/api/users/disableUser").param("userId", bobId).header("Authorization", bearer(hr)))
                .andExpect(status().isOk());
        login("bob@erp.test", "bob-password-1").andExpect(status().isForbidden());
        mvc.perform(post("/api/users/enableUser").param("userId", bobId).header("Authorization", bearer(hr)))
                .andExpect(status().isOk());
        login("bob@erp.test", "bob-password-1").andExpect(status().isOk());
    }

    @Test
    @Order(5)
    void passwordChangeRequiresOldPasswordAndTakesEffect() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        createUser(admin, "Dave", "dave@erp.test", "dave-password-1");
        String dave = token("dave@erp.test", "dave-password-1");

        mvc.perform(post("/api/users/change-password").header("Authorization", bearer(dave))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"nope\",\"newPassword\":\"dave-password-2\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/users/change-password").header("Authorization", bearer(dave))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"dave-password-1\",\"newPassword\":\"dave-password-2\"}"))
                .andExpect(status().isNoContent());

        login("dave@erp.test", "dave-password-1").andExpect(status().isUnauthorized());
        login("dave@erp.test", "dave-password-2").andExpect(status().isOk());
    }

    @Test
    @Order(6)
    void logoutRevokesTheToken() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        createUser(admin, "Erin", "erin@erp.test", "erin-password-1");
        String erin = token("erin@erp.test", "erin-password-1");

        mvc.perform(get("/api/users/me").header("Authorization", bearer(erin))).andExpect(status().isOk());
        mvc.perform(post("/auth/logout").header("Authorization", bearer(erin))).andExpect(status().isNoContent());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(erin))).andExpect(status().isUnauthorized());
        // other sessions of the same user are unaffected
        String again = token("erin@erp.test", "erin-password-1");
        mvc.perform(get("/api/users/me").header("Authorization", bearer(again))).andExpect(status().isOk());
        mvc.perform(post("/auth/logout")).andExpect(status().isUnauthorized());
    }

    private ResultActions me(String token) throws Exception {
        return mvc.perform(get("/api/users/me").header("Authorization", bearer(token)));
    }

    private ResultActions manage(String token, String action, String userId) throws Exception {
        return mvc.perform(post("/api/users/" + action).param("userId", userId).header("Authorization", bearer(token)));
    }

    private String roleId(String token, String name) throws Exception {
        return JsonPath.read(mvc.perform(get("/api/roles/by-name/{name}", name).header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    @Test
    @Order(7)
    void disablingOrDeletingAnAccountRevokesItsTokensImmediately() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String finnId = createUser(admin, "Finn", "finn@erp.test", "finn-password-1");
        String finn = token("finn@erp.test", "finn-password-1");
        me(finn).andExpect(status().isOk());

        manage(admin, "disableUser", finnId).andExpect(status().isOk());
        me(finn).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", containsString("invalid_token")));

        // enabling the account again does not bring old tokens back
        manage(admin, "enableUser", finnId).andExpect(status().isOk());
        me(finn).andExpect(status().isUnauthorized());
        String second = token("finn@erp.test", "finn-password-1");
        me(second).andExpect(status().isOk());

        mvc.perform(put("/api/users").header("Authorization", bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"%s\",\"active\":false}".formatted(finnId))).andExpect(status().isOk());
        me(second).andExpect(status().isUnauthorized());

        manage(admin, "enableUser", finnId).andExpect(status().isOk());
        String third = token("finn@erp.test", "finn-password-1");
        me(third).andExpect(status().isOk());
        mvc.perform(delete("/api/users/{id}", finnId).header("Authorization", bearer(admin)))
                .andExpect(status().isNoContent());
        me(third).andExpect(status().isUnauthorized());
        me(admin).andExpect(status().isOk());
    }

    @Test
    @Order(8)
    void passwordChangeRevokesOldTokensButNotTheNextLogin() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        createUser(admin, "Gina", "gina@erp.test", "gina-password-1");
        String stolen = token("gina@erp.test", "gina-password-1");
        String current = token("gina@erp.test", "gina-password-1");

        mvc.perform(post("/api/users/change-password").header("Authorization", bearer(current))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"gina-password-1\",\"newPassword\":\"gina-password-2\"}"))
                .andExpect(status().isNoContent());

        me(stolen).andExpect(status().isUnauthorized());
        me(current).andExpect(status().isUnauthorized());
        me(token("gina@erp.test", "gina-password-2")).andExpect(status().isOk()); // usually within the same second
    }

    @Test
    @Order(9)
    void losingARoleRevokesTokensThatStillCarryIt() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String ivyId = createUser(admin, "Ivy", "ivy@erp.test", "ivy-password-1");
        mvc.perform(post("/api/users/assign-role").param("userId", ivyId).param("roleName", "HR")
                .header("Authorization", bearer(admin))).andExpect(status().isOk());
        String hr = token("ivy@erp.test", "ivy-password-1");
        mvc.perform(get("/api/users").header("Authorization", bearer(hr))).andExpect(status().isOk());

        mvc.perform(post("/api/users/remove-role").param("userId", ivyId).param("roleId", roleId(admin, "HR"))
                .header("Authorization", bearer(admin))).andExpect(status().isOk());
        mvc.perform(get("/api/users").header("Authorization", bearer(hr))).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users").header("Authorization", bearer(token("ivy@erp.test", "ivy-password-1"))))
                .andExpect(status().isForbidden());

        // deleting a role takes it away from everyone who has it
        mvc.perform(post("/api/users/assign-role").param("userId", ivyId).param("roleName", "GUEST")
                .header("Authorization", bearer(admin))).andExpect(status().isOk());
        String guest = token("ivy@erp.test", "ivy-password-1");
        mvc.perform(delete("/api/roles/{id}", roleId(admin, "GUEST")).header("Authorization", bearer(admin)))
                .andExpect(status().isNoContent());
        me(guest).andExpect(status().isUnauthorized());
        me(token("ivy@erp.test", "ivy-password-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(1));
        me(admin).andExpect(status().isOk());
    }

    @Test
    @Order(10)
    void disabledManagerCannotReactivateOrPromoteItselfEvenIfTheRevocationIsLost() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String jackId = createUser(admin, "Jack", "jack@erp.test", "jack-password-1");
        mvc.perform(post("/api/users/assign-role").param("userId", jackId).param("roleName", "HR")
                .header("Authorization", bearer(admin))).andExpect(status().isOk());
        String jack = token("jack@erp.test", "jack-password-1");
        manage(admin, "disableUser", jackId).andExpect(status().isOk());
        manage(jack, "enableUser", jackId).andExpect(status().isUnauthorized());

        assertThat(redis.delete("jwt:valid_from:" + jackId)).isTrue(); // e.g. Redis restarted without its data
        manage(jack, "enableUser", jackId).andExpect(status().isForbidden());
        mvc.perform(post("/api/users/assign-role").param("userId", jackId).param("roleName", "MANAGER")
                .header("Authorization", bearer(jack))).andExpect(status().isForbidden());
        mvc.perform(put("/api/users").header("Authorization", bearer(jack)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"%s\",\"active\":true}".formatted(jackId))).andExpect(status().isForbidden());
        login("jack@erp.test", "jack-password-1").andExpect(status().isForbidden());
    }

    @Test
    @Order(11)
    void disabledAdministratorIsRejectedByEveryEndpointEvenIfTheRevocationIsLost() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String leoId = createUser(admin, "Leo", "leo@erp.test", "leo-password-1");
        String miaId = createUser(admin, "Mia", "mia@erp.test", "mia-password-1");
        for (String role : new String[] {"ADMIN", "HR"}) {
            mvc.perform(post("/api/users/assign-role").param("userId", leoId).param("roleName", role)
                    .header("Authorization", bearer(admin))).andExpect(status().isOk());
        }
        String userRole = roleId(admin, "USER");
        String saleRole = roleId(admin, "SALE");
        String leo = token("leo@erp.test", "leo-password-1");
        manage(admin, "disableUser", leoId).andExpect(status().isOk());

        // Redis restarted without its data
        redis.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });

        for (MockHttpServletRequestBuilder request : List.of(
                get("/api/users/me"),
                get("/api/users"),
                get("/api/users/{id}", miaId),
                get("/api/users/by-email").param("email", "mia@erp.test"),
                put("/api/users").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"%s\",\"active\":true}".formatted(leoId)),
                put("/api/users").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"%s\",\"active\":false}".formatted(miaId)),
                post("/api/users/createUser").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Alt\",\"email\":\"alt@erp.test\",\"password\":\"alt-password-1\"}"),
                post("/api/users/assign-role").param("userId", miaId).param("roleName", "ADMIN"),
                post("/api/users/remove-role").param("userId", miaId).param("roleId", userRole),
                post("/api/users/change-password").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"leo-password-1\",\"newPassword\":\"leo-password-2\"}"),
                post("/api/users/disableUser").param("userId", miaId),
                post("/api/users/enableUser").param("userId", leoId),
                delete("/api/users/{id}", miaId),
                get("/api/roles"),
                get("/api/roles/{id}", saleRole),
                get("/api/roles/by-name/SALE"),
                delete("/api/roles/{id}", saleRole))) {
            mvc.perform(request.header("Authorization", bearer(leo)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("Your account is disabled"));
        }

        mvc.perform(get("/api/users/{id}", miaId).header("Authorization", bearer(admin))).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.roles.length()").value(1));
        roleId(admin, "SALE"); // still exists
        login("alt@erp.test", "alt-password-1").andExpect(status().isUnauthorized());
        login("leo@erp.test", "leo-password-1").andExpect(status().isForbidden()); // password unchanged, still disabled
    }

    private ResultActions assign(String token, String userId, String role) throws Exception {
        return mvc.perform(post("/api/users/assign-role").param("userId", userId).param("roleName", role)
                .header("Authorization", bearer(token)));
    }

    private ResultActions update(String token, String userId, String name, boolean active) throws Exception {
        return mvc.perform(put("/api/users").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"%s\",\"name\":\"%s\",\"active\":%s}".formatted(userId, name, active)));
    }

    private void assertUnchanged(String token, String userId, String name, int roles) throws Exception {
        mvc.perform(get("/api/users/{id}", userId).header("Authorization", bearer(token))).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(name))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.roles.length()").value(roles));
    }

    @Test
    @Order(12)
    void grantedRoleCannotBeUsedWithATokenFromBeforeTheGrant() throws Exception {
        String admin = token("admin@erp.test", ADMIN_PASSWORD);
        String noraId = createUser(admin, "Nora", "nora@erp.test", "nora-password-1");
        String omarId = createUser(admin, "Omar", "omar@erp.test", "omar-password-1");
        String paulaId = createUser(admin, "Paula", "paula@erp.test", "paula-password-1");
        assign(admin, paulaId, "ADMIN").andExpect(status().isOk());

        // USER becomes HR
        String userToken = token("nora@erp.test", "nora-password-1");
        assign(admin, noraId, "HR").andExpect(status().isOk());
        me(userToken).andExpect(status().isOk()); // still valid, but only with the roles it was issued with
        update(userToken, omarId, "changed", true).andExpect(status().isForbidden());
        update(userToken, omarId, "Omar", false).andExpect(status().isForbidden());
        manage(userToken, "disableUser", omarId).andExpect(status().isForbidden());
        mvc.perform(get("/api/users").header("Authorization", bearer(userToken))).andExpect(status().isForbidden());
        update(userToken, noraId, "Nora N.", false).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Nora N."))
                .andExpect(jsonPath("$.active").value(true));
        assertUnchanged(admin, omarId, "Omar", 1);

        String hrToken = token("nora@erp.test", "nora-password-1");
        update(hrToken, omarId, "Omar O.", false).andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Omar O."))
                .andExpect(jsonPath("$.active").value(false));
        manage(hrToken, "enableUser", omarId).andExpect(status().isOk());

        // HR becomes ADMIN
        assign(admin, noraId, "ADMIN").andExpect(status().isOk());
        assign(hrToken, omarId, "ADMIN").andExpect(status().isForbidden());
        update(hrToken, paulaId, "changed", false).andExpect(status().isForbidden());
        manage(hrToken, "disableUser", paulaId).andExpect(status().isForbidden());
        manage(hrToken, "enableUser", paulaId).andExpect(status().isForbidden());
        assign(hrToken, paulaId, "SALE").andExpect(status().isForbidden());
        mvc.perform(post("/api/users/remove-role").param("userId", paulaId).param("roleId", roleId(admin, "ADMIN"))
                .header("Authorization", bearer(hrToken))).andExpect(status().isForbidden());
        mvc.perform(delete("/api/users/{id}", omarId).header("Authorization", bearer(hrToken)))
                .andExpect(status().isForbidden());
        assertUnchanged(admin, omarId, "Omar O.", 1);
        assertUnchanged(admin, paulaId, "Paula", 2);
        assign(hrToken, omarId, "SALE").andExpect(status().isOk()); // what HR may do still works

        String adminToken = token("nora@erp.test", "nora-password-1");
        assign(adminToken, omarId, "ADMIN").andExpect(status().isOk());
        update(adminToken, paulaId, "Paula P.", false).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(delete("/api/users/{id}", omarId).header("Authorization", bearer(adminToken)))
                .andExpect(status().isNoContent());
    }
}
