package com.accoffice;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "BOOTSTRAP_ADMIN_PASSWORD="})
@AutoConfigureMockMvc
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class AccountIntegrationTest {
    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcClient db;
    private long admin;
    private long employee;
    private static final String PASSWORD = "ExampleOnly123";

    @BeforeEach
    void accounts() {
        admin = seed("test_admin", UserRole.ADMIN);
        employee = seed("test_user", UserRole.USER);
    }

    long seed(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@example.org");
        u.setPasswordHash(encoder.encode(PASSWORD));
        u.setRole(role);
        u.setFullName(username);
        return users.saveAndFlush(u).getId();
    }

    ResultActions login(String name, String password, String ip) throws Exception {
        return http.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("username", name, "password", password)))
                .with(req -> { req.setRemoteAddr(ip); return req; }));
    }

    String token(String name) throws Exception {
        var result = login(name, PASSWORD, "192.0.2.10").andExpect(status().isOk()).andReturn();
        return "Bearer " + json.readTree(result.getResponse().getContentAsByteArray()).at("/data/accessToken").asText();
    }

    ResultActions me(String token) throws Exception {
        return http.perform(get("/api/auth/me").header("Authorization", token));
    }

    @Test
    void accountThresholdIsSharedByEmailAndNameAndExpires() throws Exception {
        for (int i = 0; i < 5; i++) {
            login(i % 2 == 0 ? "test_USER" : "test_user@example.org", "bad", "192.0.2." + i)
                    .andExpect(status().isUnauthorized());
        }
        login("test_user", PASSWORD, "192.0.2.11")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("phút")));
        token("test_admin");
        // After 5m initial lockout expires, 6th wrong attempt escalates to 10m; after 16m all expire.
        db.sql("UPDATE login_attempts SET ts=now()-interval '6 minutes' WHERE login_key='test_user'").update();
        login("test_user", "bad", "192.0.2.12").andExpect(status().isUnauthorized());
        login("test_user", PASSWORD, "192.0.2.13").andExpect(status().isTooManyRequests());
        db.sql("UPDATE login_attempts SET ts=now()-interval '16 minutes' WHERE login_key='test_user'").update();
        token("test_user@example.org");
    }

    @Test
    void ipThresholdDoesNotLockOtherAddresses() throws Exception {
        for (int i = 0; i < 8; i++) {
            login("unknown" + i, "bad", "192.0.2.20").andExpect(status().isUnauthorized());
        }
        login("test_user", PASSWORD, "192.0.2.20").andExpect(status().isTooManyRequests());
        token("test_user");
    }

    @Test
    void revokesOnlySelectedSessions() throws Exception {
        String one = token("test_user");
        String two = token("test_user");
        http.perform(post("/api/auth/logout").header("Authorization", one)).andExpect(status().isOk());
        me(one).andExpect(status().isUnauthorized());
        me(two).andExpect(status().isOk());
        String three = token("test_user");
        http.perform(post("/api/auth/logout?all=true").header("Authorization", two)).andExpect(status().isOk());
        me(two).andExpect(status().isUnauthorized());
        me(three).andExpect(status().isUnauthorized());
    }

    @Test
    void passwordChangeRevokesEverySession() throws Exception {
        String one = token("test_user");
        String two = token("test_user");
        http.perform(post("/api/auth/change-password").header("Authorization", one)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(
                        Map.of("oldPassword", PASSWORD, "newPassword", "AnotherExample321"))))
                .andExpect(status().isOk());
        me(one).andExpect(status().isUnauthorized());
        me(two).andExpect(status().isUnauthorized());
        login("test_user", "AnotherExample321", "192.0.2.11").andExpect(status().isOk());
    }

    @Test
    void onlyAdminCanManageUsersAndCannotLockSelf() throws Exception {
        String user = token("test_user");
        String actor = token("test_admin");
        http.perform(get("/api/admin/users")).andExpect(status().isUnauthorized());
        for (String path : new String[]{"users", "activity", "settings"}) {
            http.perform(get("/api/admin/" + path).header("Authorization", user)).andExpect(status().isForbidden());
        }
        http.perform(get("/api/admin/users").header("Authorization", actor)).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("password"))));
        String input = """
                {"fullName":"Test User","role":"USER","active":false}
                """;
        http.perform(put("/api/admin/users/" + admin).header("Authorization", actor)
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isBadRequest());
        http.perform(put("/api/admin/users/" + employee).header("Authorization", actor)
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isOk());
        me(user).andExpect(status().isUnauthorized());
        login("test_user", PASSWORD, "192.0.2.11").andExpect(status().isForbidden());
        http.perform(get("/api/admin/activity?size=1&userId=" + admin).header("Authorization", actor))
                .andExpect(jsonPath("$.data.items[0].action").value("Sửa tài khoản"))
                .andExpect(content().string(not(containsString(PASSWORD))));
    }

    @Test
    void changingRoleRevokesOldSessionAndPreservesEmailLogin() throws Exception {
        String actor = token("test_admin");
        String old = token("test_user");
        String input = """
                {"fullName":"Test User","role":"ADMIN","active":true,"email":"test_user@example.org"}
                """;
        http.perform(put("/api/admin/users/" + employee).header("Authorization", actor)
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isOk());
        me(old).andExpect(status().isUnauthorized());
        http.perform(get("/api/admin/users").header("Authorization", token("TEST_USER@example.org")))
                .andExpect(status().isOk());
    }

    @Test
    void validSettingsPropagateAndInvalidPricesAreRejected() throws Exception {
        String actor = token("test_admin");
        String input = """
            {"vatRate":0,"packages":[{"label":"Basic","price":123}],"legalEntities":[]}
            """;
        http.perform(put("/api/admin/settings").header("Authorization", actor)
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isOk());
        http.perform(get("/api/settings/vat").header("Authorization", token("test_user")))
                .andExpect(jsonPath("$.data").value(0));
        for (String invalid : new String[]{"-1", "1.5"}) {
            http.perform(put("/api/admin/settings").header("Authorization", actor)
                    .contentType(MediaType.APPLICATION_JSON).content(input.replace("123", invalid)))
                    .andExpect(status().isBadRequest());
        }
        http.perform(get("/api/admin/settings").header("Authorization", actor))
                .andExpect(jsonPath("$.data.packages[0].price").value(123));
    }
}
