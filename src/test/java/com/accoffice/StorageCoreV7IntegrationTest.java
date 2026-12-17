package com.accoffice;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.StorageCleanupJob;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "BOOTSTRAP_ADMIN_PASSWORD="})
@AutoConfigureMockMvc
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class StorageCoreV7IntegrationTest {

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired StoredFileRepository files;
    @Autowired JdbcClient db;
    @Autowired StorageCleanupJob cleanupJob;
    @MockBean MinioStorageAdapter adapter;

    private String loginToken(String username) throws Exception {
        var res = http.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", "ExampleOnly123")))
                        .with(req -> { req.setRemoteAddr("192.0.2.55"); return req; }))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString()).get("data").get("accessToken").asText();
    }

    private User createUser(String username, UserRole role) {
        var u = new User();
        u.setUsername(username);
        u.setEmail(username + "@example.org");
        u.setPasswordHash(encoder.encode("ExampleOnly123"));
        u.setFullName(username);
        u.setRole(role);
        u.setActive(true);
        return users.saveAndFlush(u);
    }

    @Test
    void v7CompanyApisNeverExposePersonalFilesAndCleanupSkipsPersonalUploads() throws Exception {
        User admin = createUser("v7_admin", UserRole.ADMIN);
        User an = createUser("v7_an", UserRole.USER);
        User binh = createUser("v7_binh", UserRole.USER);

        String adminToken = loginToken("v7_admin");
        String binhToken = loginToken("v7_binh");

        StoredFile shared = new StoredFile();
        shared.setSection("phanmem");
        shared.setPrefixPath("public-dir");
        shared.setName("shared-tool.zip");
        shared.setMime("application/zip");
        shared.setSize(100);
        shared.setMinioKey("library/" + UUID.randomUUID());
        shared.setInternal(false);
        shared.setReady(true);
        shared.setScope("SHARED");
        shared.setOwnerId(null);
        shared.setStatus("READY");
        shared.setCreatedBy(admin.getId());
        files.saveAndFlush(shared);

        StoredFile anPersonal = new StoredFile();
        anPersonal.setSection("phanmem");
        anPersonal.setPrefixPath("an-secret-folder");
        anPersonal.setName("an-private.pdf");
        anPersonal.setMime("application/pdf");
        anPersonal.setSize(200);
        anPersonal.setMinioKey("users/" + an.getId() + "/objects/" + UUID.randomUUID());
        anPersonal.setInternal(true);
        anPersonal.setReady(true);
        anPersonal.setScope("PERSONAL");
        anPersonal.setOwnerId(an.getId());
        anPersonal.setStatus("READY");
        anPersonal.setCreatedBy(an.getId());
        files.saveAndFlush(anPersonal);

        // Stale PERSONAL uploading (>3h) must NOT be deleted by 2h company upload sweep
        StoredFile anUploading = new StoredFile();
        anUploading.setSection("phanmem");
        anUploading.setPrefixPath("");
        anUploading.setName("an-uploading.pdf");
        anUploading.setMime("application/pdf");
        anUploading.setSize(300);
        anUploading.setMinioKey("staging/personal/" + an.getId() + "/" + UUID.randomUUID());
        anUploading.setInternal(true);
        anUploading.setReady(false);
        anUploading.setScope("PERSONAL");
        anUploading.setOwnerId(an.getId());
        anUploading.setStatus("UPLOADING");
        anUploading.setCreatedBy(an.getId());
        anUploading.setCreatedAt(OffsetDateTime.now().minusHours(3));
        files.saveAndFlush(anUploading);

        // Both USER and ADMIN must never see PERSONAL files or folders in /api/files*
        for (String tok : new String[]{binhToken, adminToken}) {
            http.perform(get("/api/files?section=phanmem").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].name", hasItem("shared-tool.zip")))
                    .andExpect(jsonPath("$.data[*].name", not(hasItem("an-private.pdf"))));

            http.perform(get("/api/files/search?section=phanmem&internal=true").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[*].name", not(hasItem("an-private.pdf"))));

            http.perform(get("/api/files/folders?section=phanmem").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data", not(hasItem("an-secret-folder"))));

            http.perform(get("/api/files/" + anPersonal.getId() + "/download-url").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isNotFound());
            http.perform(get("/api/files/" + anPersonal.getId() + "/content").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isNotFound());
        }

        // Even ADMIN cannot mutate PERSONAL file via company endpoints
        http.perform(patch("/api/files/" + anPersonal.getId())
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prefixPath\":\"\",\"fileName\":\"hijacked.pdf\",\"internal\":false}"))
                .andExpect(status().isNotFound());
        http.perform(delete("/api/files/" + anPersonal.getId())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound());

        cleanupJob.sweepExpiredCompanyUploads();
        assertTrue(files.findById(anUploading.getId()).isPresent());
    }

    @Test
    void v7LegacySyncTriggerProducesZeroDriftWhenPreV7BackendWrites() {
        User admin = createUser("v7_legacy_admin", UserRole.ADMIN);
        String k1 = "library/legacy-" + UUID.randomUUID();
        String k2 = "staging/legacy-" + UUID.randomUUID();

        // Simulate pre-V7 INSERTs (only legacy columns is_internal and ready specified)
        db.sql("""
                INSERT INTO files (section, prefix_path, name, mime, size, minio_key, is_internal, ready, created_by)
                VALUES ('phanmem', 'legacy', 'internal.zip', 'application/zip', 10, ?, TRUE, TRUE, ?)
                """).param(k1).param(admin.getId()).update();
        db.sql("""
                INSERT INTO files (section, prefix_path, name, mime, size, minio_key, is_internal, ready, created_by)
                VALUES ('phanmem', 'legacy', 'partial.zip', 'application/zip', 20, ?, FALSE, FALSE, ?)
                """).param(k2).param(admin.getId()).update();

        // Simulate pre-V7 UPDATEs
        db.sql("UPDATE files SET is_internal = FALSE WHERE minio_key = ?").param(k1).update();
        db.sql("UPDATE files SET ready = TRUE WHERE minio_key = ?").param(k2).update();

        Long drift = db.sql("""
                SELECT COUNT(*) FROM files
                WHERE scope IN ('SHARED', 'INTERNAL')
                  AND ((scope = 'INTERNAL') <> is_internal OR (status = 'READY') <> ready)
                """).query(Long.class).single();
        assertEquals(0L, drift);

        String k1Scope = db.sql("SELECT scope FROM files WHERE minio_key = ?").param(k1).query(String.class).single();
        String k2Status = db.sql("SELECT status FROM files WHERE minio_key = ?").param(k2).query(String.class).single();
        assertEquals("SHARED", k1Scope);
        assertEquals("READY", k2Status);
    }
}
