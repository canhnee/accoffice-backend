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
    @Autowired jakarta.persistence.EntityManager entities;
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

    @Test
    void taxReadsAreSharedButImportRequiresAdminAndMatchingPreview() throws Exception {
        String userToken = token("test_user");
        String adminToken = token("test_admin");
        http.perform(get("/api/tax/packages").header("Authorization", userToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].price").isNumber())
                .andExpect(jsonPath("$.data[0].legalEntities").doesNotExist());
        http.perform(get("/api/tax/mst/abc").header("Authorization", userToken))
                .andExpect(status().isBadRequest());
        String csv = "\uFEFFma_tinh,ten_tinh,ma_xa,ten_xa,ma_cq,ten_cq\n"
                + "01,Tỉnh mẫu,001,Xã Đông,0009,\"BHXH, Khu 1\"\n";
        upload(userToken, csv, true, null).andExpect(status().isForbidden());
        int count = db.sql("select count(*) from bhxh").query(Integer.class).single();
        String revision = preview(adminToken, csv, true);
        org.junit.jupiter.api.Assertions.assertEquals(count, db.sql("select count(*) from bhxh").query(Integer.class).single());
        upload(adminToken, csv, false, revision).andExpect(status().isConflict());
        upload(adminToken, csv, true, revision).andExpect(status().isOk());
        http.perform(get("/api/tax/bhxh/provinces").header("Authorization", userToken))
                .andExpect(jsonPath("$.data[0].code").value("01"));
        http.perform(get("/api/tax/bhxh?province=02").header("Authorization", userToken))
                .andExpect(jsonPath("$.data").isEmpty());
        String changed = csv.replace("0009", "0020");
        String stale = preview(adminToken, changed, false);
        String tsv = "ma_tinh\tten_tinh\tma_xa\tten_xa\tma_cq\tten_cq\n02\tTỉnh B\t002\tXã B\t03\tBHXH B";
        upload(adminToken, tsv, false, preview(adminToken, tsv, false)).andExpect(status().isOk());
        upload(adminToken, changed, false, stale).andExpect(status().isConflict());
        upload(adminToken, csv + "01,Tỉnh mẫu,001,Xã Đông,99,Khác", true, revision)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("Dòng 3")));
        upload(adminToken, csv.replace("0009", ""), true, revision)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("ma_cq")));
        http.perform(get("/api/tax/bhxh?province=01").header("Authorization", userToken))
                .andExpect(jsonPath("$.data[0].agency").value("0009"))
                .andExpect(jsonPath("$.data[0].office").value("BHXH, Khu 1"));
        upload(adminToken, changed, false, preview(adminToken, changed, false))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updated").value(1));
        upload(adminToken, csv, true, preview(adminToken, csv, true))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.removed").value(1));
    }

    private String preview(String token, String csv, boolean replace) throws Exception {
        var response = upload(token, csv, replace, null).andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).at("/data/revision").asText();
    }

    private ResultActions upload(String token, String csv, boolean replace, String revision) throws Exception {
        var req = multipart("/api/admin/bhxh/import").file("file", csv.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .param("replace", Boolean.toString(replace)).header("Authorization", token);
        if (revision != null) req.param("revision", revision);
        return http.perform(req);
    }

    @Test
    void libraryHidesStagingAndRestrictedContentAndChecksEveryWrite() throws Exception {
        String adminToken = token("test_admin");
        String userToken = token("test_user");
        long id = db.sql("""
                insert into files(section,prefix_path,name,mime,size,minio_key,is_internal,ready)
                values ('phanmem','Demo','test.txt','text/plain',3,'library/test-unique',true,false) returning id
                """).query(Long.class).single();
        String url = "/api/files/" + id;
        http.perform(get("/api/files").header("Authorization", adminToken))
                .andExpect(content().string(not(containsString("test.txt"))));
        http.perform(get(url + "/content").header("Authorization", adminToken)).andExpect(status().isNotFound());
        db.sql("update files set ready=true where id=?").param(id).update();
        entities.clear();
        http.perform(get("/api/files").header("Authorization", adminToken))
                .andExpect(content().string(containsString("test.txt")));
        http.perform(get("/api/files").header("Authorization", userToken))
                .andExpect(content().string(not(containsString("test.txt"))));
        for (String path : new String[]{"/content", "/download-url"}) {
            http.perform(get(url + path).header("Authorization", userToken)).andExpect(status().isForbidden());
        }
        var location = Map.of("prefixPath", "Demo/Token", "fileName", "new.txt", "internal", false);
        http.perform(patch(url).header("Authorization", userToken).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(location))).andExpect(status().isForbidden());
        http.perform(delete(url).header("Authorization", userToken)).andExpect(status().isForbidden());
        http.perform(post(url + "/complete").header("Authorization", userToken)).andExpect(status().isForbidden());
        http.perform(patch(url).header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(location))).andExpect(status().isOk());
        http.perform(get(url + "/download-url").header("Authorization", userToken))
                .andExpect(jsonPath("$.data.url").value(url + "/content"));
        http.perform(patch("/api/files/folder").header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("from", "Demo", "to", "Kits", "internal", false))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(1));
        http.perform(get("/api/files").header("Authorization", userToken))
                .andExpect(content().string(containsString("Kits/Token")));
        http.perform(delete(url + "?cancel=true").header("Authorization", adminToken)).andExpect(status().isConflict());
        http.perform(get("/api/files/banks").header("Authorization", userToken))
                .andExpect(jsonPath("$.data.MB", containsString("MBBank")))
                .andExpect(jsonPath("$.data.NAB", containsString("NamABank")))
                .andExpect(jsonPath("$.data.SMBC", containsString("Sumitomo")));
    }

    @Test
    void onlyAdminPublishesGuides() throws Exception {
        String adminToken = token("test_admin");
        String userToken = token("test_user");
        byte[] body = json.writeValueAsBytes(Map.of("title", "Guide title", "bodyMarkdown", "## Markdown"));
        http.perform(post("/api/articles").header("Authorization", userToken).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isForbidden());
        var response = http.perform(post("/api/articles").header("Authorization", adminToken).contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isOk()).andReturn().getResponse();
        String url = "/api/articles/" + json.readTree(response.getContentAsByteArray()).at("/data/id").asLong();
        http.perform(get("/api/articles").header("Authorization", userToken))
                .andExpect(content().string(containsString("Guide title")));
        http.perform(delete(url).header("Authorization", userToken)).andExpect(status().isForbidden());
        http.perform(delete(url).header("Authorization", adminToken)).andExpect(status().isOk());
    }
}
