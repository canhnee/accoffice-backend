package com.accoffice;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.library.model.Article;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.ArticleRepository;
import com.accoffice.library.repository.StoredFileRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Map;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "app.jwt.secret=test-jwt-secret-key-at-least-32-bytes-long-2026"
})
@AutoConfigureMockMvc
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class Phase0StabilizationIntegrationTest {

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired StoredFileRepository files;
    @Autowired ArticleRepository articles;
    @Autowired JdbcClient db;
    @MockBean MinioStorageService storage;

    private static final String PASSWORD = "ExampleOnly123";
    private long adminId;
    private long userId;
    private long otherUserId;

    @BeforeEach
    void seedData() {
        adminId = seedUser("p0_admin", UserRole.ADMIN);
        userId = seedUser("p0_user", UserRole.USER);
        otherUserId = seedUser("p0_other", UserRole.USER);
    }

    private long seedUser(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@example.org");
        u.setPasswordHash(encoder.encode(PASSWORD));
        u.setRole(role);
        u.setFullName(username);
        return users.saveAndFlush(u).getId();
    }

    private Map<String, String> loginTokens(String username) throws Exception {
        var res = http.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", PASSWORD)))
                        .with(req -> { req.setRemoteAddr("192.0.2.50"); return req; }))
                .andExpect(status().isOk())
                .andReturn();
        var data = json.readTree(res.getResponse().getContentAsString()).get("data");
        return Map.of(
                "access", data.get("accessToken").asText(),
                "refresh", data.get("refreshToken").asText()
        );
    }

    private StoredFile seedFile(String section, String prefix, String name, long size, boolean internal, boolean ready) {
        StoredFile f = new StoredFile();
        f.setSection(section);
        f.setPrefixPath(prefix);
        f.setName(name);
        f.setMime("application/pdf");
        f.setSize(size);
        f.setMinioKey("library/" + section + "-" + name);
        f.setInternal(internal);
        f.setReady(ready);
        f.setCreatedBy(adminId);
        return files.saveAndFlush(f);
    }

    @Test
    void librarySearchFoldersAndDownloadRespectIsInternalAndUnaccentedSearch() throws Exception {
        StoredFile shared1 = seedFile("phanmem", "Ke Toan/2026", "Hướng dẫn kê khai thuế.pdf", 1024, false, true);
        StoredFile shared2 = seedFile("phanmem", "Ke Toan", "Bao cao tai chinh.pdf", 2048, false, true);
        StoredFile internal1 = seedFile("phanmem", "Noi Bo/Mat", "Quy trinh noi bo.pdf", 4096, true, true);
        seedFile("phanmem", "Tam", "Chua xong.pdf", 999, false, false);

        String adminToken = loginTokens("p0_admin").get("access");
        String userToken = loginTokens("p0_user").get("access");

        // USER: GET /api/files only sees shared ready files
        http.perform(get("/api/files").param("section", "phanmem").header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].name", hasItem("Hướng dẫn kê khai thuế.pdf")))
                .andExpect(jsonPath("$.data[*].name", not(hasItem("Quy trinh noi bo.pdf"))));

        // USER: search with internal=true returns empty and leaks 0 stats
        http.perform(get("/api/files/search").param("section", "phanmem").param("internal", "true")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0))
                .andExpect(jsonPath("$.data.totalSize").value(0));

        // USER: unaccented search finds Vietnamese filename without leaking internal files
        http.perform(get("/api/files/search").param("section", "phanmem").param("q", "huong dan ke khai")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.totalSize").value(1024))
                .andExpect(jsonPath("$.data.items[0].name").value("Hướng dẫn kê khai thuế.pdf"));

        // USER: folders excludes internal folder names
        http.perform(get("/api/files/folders").param("section", "phanmem")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasItem("Ke Toan/2026")))
                .andExpect(jsonPath("$.data", not(hasItem("Noi Bo"))))
                .andExpect(jsonPath("$.data", not(hasItem("Noi Bo/Mat"))));

        // ADMIN: search internal=true sees internal file and folder
        http.perform(get("/api/files/search").param("section", "phanmem").param("internal", "true")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.totalSize").value(4096))
                .andExpect(jsonPath("$.data.items[0].internal").value(true));

        http.perform(get("/api/files/folders").param("section", "phanmem").param("internal", "true")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasItem("Noi Bo/Mat")));

        // download-url & content permission check
        http.perform(get("/api/files/" + internal1.getId() + "/download-url")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        http.perform(get("/api/files/" + shared1.getId() + "/download-url")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("/api/files/" + shared1.getId() + "/content"));

        http.perform(get("/api/files/" + internal1.getId() + "/content")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        when(storage.open(shared2.getMinioKey())).thenThrow(new RuntimeException("not streamed here"));
    }

    @Test
    void articlesSearchAndDetailWorkCorrectly() throws Exception {
        Article a = new Article();
        a.setTitle("Hướng dẫn quyết toán thuế 2026");
        a.setBodyMarkdown("Nội dung chi tiết quyết toán.");
        a.setCreatedBy(adminId);
        a.setUpdatedAt(OffsetDateTime.now());
        a = articles.saveAndFlush(a);

        String userToken = loginTokens("p0_user").get("access");

        http.perform(get("/api/articles/search").param("q", "quyết toán").param("page", "0").param("size", "10")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.data.items[0].title").value("Hướng dẫn quyết toán thuế 2026"));

        http.perform(get("/api/articles/" + a.getId()).header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bodyMarkdown").value("Nội dung chi tiết quyết toán."));
    }

    @Test
    void refreshTokenRotationAndRevocationFlowsWork() throws Exception {
        var tokens = loginTokens("p0_user");
        String access1 = tokens.get("access");
        String refresh1 = tokens.get("refresh");

        // Rotate refresh token
        var rotatedRes = http.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("refreshToken", refresh1))))
                .andExpect(status().isOk())
                .andReturn();
        String refresh2 = json.readTree(rotatedRes.getResponse().getContentAsString())
                .get("data").get("refreshToken").asText();
        assertNotEquals(refresh1, refresh2);

        // Old refresh token cannot be reused
        http.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("refreshToken", refresh1))))
                .andExpect(status().isUnauthorized());

        // Logout all devices revokes refresh2
        http.perform(post("/api/auth/logout").param("all", "true")
                        .header("Authorization", "Bearer " + access1))
                .andExpect(status().isOk());

        http.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("refreshToken", refresh2))))
                .andExpect(status().isUnauthorized());

        // Admin lock user revokes active refresh token
        var tokens2 = loginTokens("p0_user");
        String adminToken = loginTokens("p0_admin").get("access");
        http.perform(put("/api/admin/users/" + userId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "fullName", "p0_user",
                                "email", "p0_user@example.org",
                                "role", "USER",
                                "active", false
                        ))))
                .andExpect(status().isOk());

        http.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("refreshToken", tokens2.get("refresh")))))
                .andExpect(status().isUnauthorized());

        // Admin role change revokes active session & refresh token
        var otherTokens = loginTokens("p0_other");
        http.perform(put("/api/admin/users/" + otherUserId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "fullName", "p0_other",
                                "email", "p0_other@example.org",
                                "role", "ADMIN",
                                "active", true
                        ))))
                .andExpect(status().isOk());

        http.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("refreshToken", otherTokens.get("refresh")))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void signingHistoryMetadataOnlyAndOwnershipIsolation() throws Exception {
        String userToken = loginTokens("p0_user").get("access");
        String otherToken = loginTokens("p0_other").get("access");

        var created = http.perform(post("/api/signing/history")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "tool", "Ghép PDF",
                                "filename", "bo-ho-so.pdf",
                                "detail", "2 tệp",
                                "size", 2048
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasFile").value(false))
                .andReturn();
        long historyId = json.readTree(created.getResponse().getContentAsString()).get("data").get("id").asLong();

        // Other user cannot rename or delete
        http.perform(patch("/api/signing/history/" + historyId)
                        .header("Authorization", "Bearer " + otherToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("filename", "hack.pdf"))))
                .andExpect(status().isNotFound());

        http.perform(delete("/api/signing/history/" + historyId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void librarySearchEscapesLikeWildcardsAndSeparatesBranches() throws Exception {
        seedFile("phanmem", "A_B/sub", "file-ab.pdf", 10, false, true);
        seedFile("phanmem", "AXB/sub", "file-axb.pdf", 20, false, true);
        seedFile("phanmem", "A_B/secret", "internal-ab.pdf", 40, true, true);
        seedFile("phanmem", "Docs", "100%_report.pdf", 30, false, true);

        String userToken = loginTokens("p0_user").get("access");
        String adminToken = loginTokens("p0_admin").get("access");

        // folder=A_B must NOT match AXB/sub and must NOT leak A_B/secret for USER
        http.perform(get("/api/files/search").param("section", "phanmem").param("folder", "A_B")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.totalSize").value(10))
                .andExpect(jsonPath("$.data.branchCount").value(1))
                .andExpect(jsonPath("$.data.items[0].name").value("file-ab.pdf"));

        // ADMIN with internal=true sees only A_B/secret
        http.perform(get("/api/files/search").param("section", "phanmem").param("folder", "A_B").param("internal", "true")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.totalSize").value(40))
                .andExpect(jsonPath("$.data.branchCount").value(1))
                .andExpect(jsonPath("$.data.items[0].name").value("internal-ab.pdf"));

        // q=100% must match literal % only
        http.perform(get("/api/files/search").param("section", "phanmem").param("q", "100%")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.items[0].name").value("100%_report.pdf"));

        // Pagination consistency
        http.perform(get("/api/files/search").param("section", "phanmem").param("page", "0").param("size", "1")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.totalElements").value(3))
                .andExpect(jsonPath("$.data.totalPages").value(3))
                .andExpect(jsonPath("$.data.totalSize").value(60));
    }
}
