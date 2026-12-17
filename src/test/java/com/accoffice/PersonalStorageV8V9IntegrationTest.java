package com.accoffice;

import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.signing.model.SigningHistory;
import com.accoffice.signing.repository.SigningHistoryRepository;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.PersonalStorageService;
import com.accoffice.storage.PublicationService;
import com.accoffice.storage.SigningHistoryMigrationService;
import com.accoffice.storage.TransferService;
import com.accoffice.storage.model.StorageQuota;
import com.accoffice.storage.repository.StorageQuotaRepository;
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

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "BOOTSTRAP_ADMIN_PASSWORD="})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class PersonalStorageV8V9IntegrationTest {

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired StoredFileRepository files;
    @Autowired SigningHistoryRepository histories;
    @Autowired StorageQuotaRepository quotas;
    @Autowired PersonalStorageService personal;
    @Autowired SigningHistoryMigrationService migration;
    @Autowired PublicationService publications;
    @Autowired TransferService transfers;
    @Autowired JdbcClient db;
    @MockBean MinioStorageAdapter adapter;

    private User seedUser(String username, UserRole role) {
        User u = new User();
        u.setUsername(username);
        u.setEmail(username + "@example.org");
        u.setPasswordHash(encoder.encode("ExampleOnly123"));
        u.setFullName(username);
        u.setRole(role);
        u.setActive(true);
        return users.saveAndFlush(u);
    }

    private String login(String username) throws Exception {
        var res = http.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("username", username, "password", "ExampleOnly123")))
                        .with(req -> { req.setRemoteAddr("192.0.2.88"); return req; }))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString()).get("data").get("accessToken").asText();
    }

    @Test
    void signingHistoryMigrationCoversAllSixScenariosIdempotently() {
        User an = seedUser("mig_an", UserRole.USER);

        // 1. Empty pending -> 0 migrated
        var emptyRes = migration.migratePendingSigningHistory();
        assertEquals(0, emptyRes.migratedCount());

        // 2. Metadata-only row -> stays file_id = NULL
        SigningHistory metaOnly = new SigningHistory();
        metaOnly.setUserId(an.getId());
        metaOnly.setTool("Word -> PDF");
        metaOnly.setFilename("word-only.pdf");
        metaOnly.setDetail("41 dong");
        metaOnly.setSize(0);
        metaOnly.setMinioKey(null);
        histories.saveAndFlush(metaOnly);

        // 3 & 4. Valid object + duplicate filename
        SigningHistory h1 = new SigningHistory();
        h1.setUserId(an.getId());
        h1.setTool("Ghep PDF");
        h1.setFilename("dup.pdf");
        h1.setSize(500);
        h1.setMinioKey("signing-history/" + an.getId() + "/1.pdf");
        histories.saveAndFlush(h1);

        SigningHistory h2 = new SigningHistory();
        h2.setUserId(an.getId());
        h2.setTool("Ghep PDF");
        h2.setFilename("dup.pdf");
        h2.setSize(700);
        h2.setMinioKey("signing-history/" + an.getId() + "/2.pdf");
        histories.saveAndFlush(h2);

        // 5. Missing MinIO object -> skipped cleanly without creating orphan READY file
        SigningHistory missing = new SigningHistory();
        missing.setUserId(an.getId());
        missing.setTool("Nen PDF");
        missing.setFilename("missing.pdf");
        missing.setSize(900);
        missing.setMinioKey("signing-history/" + an.getId() + "/missing.pdf");
        histories.saveAndFlush(missing);

        when(adapter.exists(h1.getMinioKey())).thenReturn(true);
        when(adapter.statObject(h1.getMinioKey())).thenReturn(new MinioStorageAdapter.ObjectStat(500L, "e1"));
        when(adapter.exists(h2.getMinioKey())).thenReturn(true);
        when(adapter.statObject(h2.getMinioKey())).thenReturn(new MinioStorageAdapter.ObjectStat(700L, "e2"));
        when(adapter.exists(missing.getMinioKey())).thenReturn(false);

        var res1 = migration.migratePendingSigningHistory();
        assertEquals(2, res1.migratedCount());
        assertEquals(1, res1.skippedMetadataOnly());
        assertEquals(1, res1.missingObjectCount());
        assertEquals(1200L, res1.migratedBytes());

        assertNull(histories.findById(metaOnly.getId()).orElseThrow().getFileId());
        assertNull(histories.findById(missing.getId()).orElseThrow().getFileId());
        assertNotNull(histories.findById(h1.getId()).orElseThrow().getFileId());
        assertNotNull(histories.findById(h2.getId()).orElseThrow().getFileId());

        StorageQuota q = quotas.findById(an.getId()).orElseThrow();
        assertEquals(1200L, q.getUsedBytes());

        // 6. Re-run is idempotent: no duplicate files, no double-counted quota
        var res2 = migration.migratePendingSigningHistory();
        assertEquals(0, res2.migratedCount());
        assertEquals(1200L, quotas.findById(an.getId()).orElseThrow().getUsedBytes());
    }

    @Test
    void crossOwnerIsolationReturns404AndAdminSupportAccessIsDeniedAndAudited() throws Exception {
        User admin = seedUser("iso_admin", UserRole.ADMIN);
        User an = seedUser("iso_an", UserRole.USER);
        User binh = seedUser("iso_binh", UserRole.USER);

        String adminTok = login("iso_admin");
        String anTok = login("iso_an");
        String binhTok = login("iso_binh");

        var folder = personal.createFolder(an.getId(), null, "HoSoRiengAn");
        var saved = personal.saveBytesToPersonal(an.getId(), folder.id(), "secret-an.pdf", "application/pdf",
                "SECRET".getBytes(StandardCharsets.UTF_8), "PERMANENT", "LIB", "RENAME", null, null);

        // Binh & Admin get 404 on An's personal file/folder/draft endpoints
        for (String tok : new String[]{binhTok, adminTok}) {
            http.perform(get("/api/me/files/" + saved.id() + "/content").header("Authorization", "Bearer " + tok))
                    .andExpect(status().isNotFound());
            http.perform(patch("/api/me/files/" + saved.id())
                            .header("Authorization", "Bearer " + tok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"hacked.pdf\"}"))
                    .andExpect(status().isNotFound());
            http.perform(patch("/api/me/folders/" + folder.id())
                            .header("Authorization", "Bearer " + tok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"hacked\"}"))
                    .andExpect(status().isNotFound());
        }

        // Admin storage overview returns aggregate numbers without leaking personal filenames
        http.perform(get("/api/admin/storage").header("Authorization", "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("secret-an.pdf"))))
                .andExpect(content().string(not(containsString("HoSoRiengAn"))));

        // Admin support-access endpoint stays disabled (403) and logs audit event
        http.perform(post("/api/admin/storage/support-access/" + an.getId())
                        .header("Authorization", "Bearer " + adminTok))
                .andExpect(status().isForbidden());
        Long deniedCount = db.sql("SELECT COUNT(*) FROM storage_events WHERE actor_id = ? AND event_type = 'SUPPORT_ACCESS_DENIED'")
                .param(admin.getId()).query(Long.class).single();
        assertEquals(1L, deniedCount);

        // An sees her own file normally
        http.perform(get("/api/me/files").header("Authorization", "Bearer " + anTok))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("secret-an.pdf")));
    }

    @Test
    void quotaReservationConflictCancelAndLoweredQuotaStillAllowsDownload() {
        User an = seedUser("q_an", UserRole.USER);
        StorageQuota q = personal.ensureQuotaLocked(an.getId());
        long tenMb = 10L * 1024 * 1024;
        long sevenMb = 7L * 1024 * 1024;
        q.setQuotaBytes(tenMb);
        quotas.saveAndFlush(q);

        when(adapter.presignPutUrl(anyString(), anyInt())).thenReturn("http://minio.test/presigned");

        var s1 = personal.createUploadSession(an.getId(),
                new PersonalStorageService.CreateUploadRequest(null, "first.pdf", "application/pdf", sevenMb, "PERMANENT", "LIB", "RENAME"),
                "idem-1");
        assertEquals(sevenMb, personal.getQuotaSummary(an.getId()).reservedBytes());
        assertEquals(tenMb - sevenMb, personal.getQuotaSummary(an.getId()).remainingBytes());

        // Second 7 MiB reservation exceeds remaining 3 MiB -> 409 Conflict with missing bytes info
        BusinessException ex = assertThrows(BusinessException.class, () ->
                personal.createUploadSession(an.getId(),
                        new PersonalStorageService.CreateUploadRequest(null, "second.pdf", "application/pdf", sevenMb, "PERMANENT", "LIB", "RENAME"),
                        "idem-2"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());

        // Cancel first -> full 10 MiB restored
        personal.cancelUpload(an.getId(), s1.uploadId());
        assertEquals(0L, personal.getQuotaSummary(an.getId()).reservedBytes());
        assertEquals(tenMb, personal.getQuotaSummary(an.getId()).remainingBytes());

        // Save 200 bytes then lower quota to 100 bytes: file remains readable, new upload blocked
        var f = personal.saveBytesToPersonal(an.getId(), null, "keep.pdf", "application/pdf",
                new byte[200], "PERMANENT", "LIB", "RENAME", null, null);
        StorageQuota q2 = personal.ensureQuotaLocked(an.getId());
        q2.setQuotaBytes(100L);
        quotas.saveAndFlush(q2);

        assertEquals(200L, personal.getReadablePersonalFile(an.getId(), f.id()).getSize());
        assertThrows(BusinessException.class, () ->
                personal.saveBytesToPersonal(an.getId(), null, "blocked.pdf", "application/pdf",
                        new byte[10], "PERMANENT", "LIB", "RENAME", null, null));
    }

    @Test
    void folderCycleTrashRestoreAndTwoStepCleanupDriftGuard() {
        User an = seedUser("tr_an", UserRole.USER);
        var parent = personal.createFolder(an.getId(), null, "Parent");
        var child = personal.createFolder(an.getId(), parent.id(), "Child");

        // Moving Parent into Child must fail with 409
        BusinessException cycleEx = assertThrows(BusinessException.class, () ->
                personal.updateFolder(an.getId(), parent.id(), child.id(), false, null));
        assertEquals(ErrorCode.CONFLICT, cycleEx.getErrorCode());

        var fInChild = personal.saveBytesToPersonal(an.getId(), child.id(), "doc.pdf", "application/pdf",
                new byte[150], "PERMANENT", "LIB", "RENAME", null, null);
        var temp1 = personal.saveBytesToPersonal(an.getId(), null, "tmp1.pdf", "application/pdf",
                new byte[100], "TEMPORARY", "SIGN", "RENAME", null, null);

        // Move folder tree to Trash -> still counts in usedBytes
        personal.moveToTrash(an.getId(), new PersonalStorageService.TrashMoveRequest(null, List.of(parent.id())));
        assertEquals(250L, personal.getQuotaSummary(an.getId()).usedBytes());
        assertThrows(BusinessException.class, () -> personal.getReadablePersonalFile(an.getId(), fInChild.id()));

        // Restore folder tree
        personal.restoreFromTrash(an.getId(), "FOLDER", parent.id(), new PersonalStorageService.RestoreRequest(null, false, "RENAME"));
        assertEquals("doc.pdf", personal.getReadablePersonalFile(an.getId(), fInChild.id()).getName());

        // 2-step cleanup drift check: preview -> keep temp1 permanent -> confirm must fail 409!
        var preview = personal.previewCleanup(an.getId(), "TEMPORARY");
        assertEquals(100L, preview.estimatedFreedBytes());

        personal.updateFile(an.getId(), temp1.id(), new PersonalStorageService.UpdateFileRequest(null, false, null, true));
        BusinessException driftEx = assertThrows(BusinessException.class, () ->
                personal.confirmCleanup(an.getId(), preview.confirmationToken()));
        assertEquals(ErrorCode.CONFLICT, driftEx.getErrorCode());

        // Add another temp file, fresh preview + confirm -> actualFreedBytes matches
        var temp2 = personal.saveBytesToPersonal(an.getId(), null, "tmp2.pdf", "application/pdf",
                new byte[80], "TEMPORARY", "SIGN", "RENAME", null, null);
        var preview2 = personal.previewCleanup(an.getId(), "TEMPORARY");
        var confirmRes = personal.confirmCleanup(an.getId(), preview2.confirmationToken());
        assertEquals(1, confirmRes.deletedCount());
        assertEquals(80L, confirmRes.actualFreedBytes());
        assertFalse(files.findById(temp2.id()).isPresent());
    }

    @Test
    void publicationVersionGuardAndTransferPartialFailureRetry() {
        User admin = seedUser("pub_admin", UserRole.ADMIN);
        User an = seedUser("pub_an", UserRole.USER);
        User binh = seedUser("pub_binh", UserRole.USER);

        var f1 = personal.saveBytesToPersonal(an.getId(), null, "mau-1.pdf", "application/pdf",
                new byte[120], "PERMANENT", "LIB", "RENAME", null, null);
        var f2 = personal.saveBytesToPersonal(an.getId(), null, "mau-2.pdf", "application/pdf",
                new byte[130], "PERMANENT", "LIB", "RENAME", null, null);
        var tempIgnored = personal.saveBytesToPersonal(an.getId(), null, "temp-ignore.pdf", "application/pdf",
                new byte[50], "TEMPORARY", "SIGN", "RENAME", null, null);

        // LIB-012: Submit -> Simulate version bump -> Admin approve must fail 409
        var pub = publications.submit(an.getId(),
                new PublicationService.SubmitPublicationRequest(f1.id(), "phanmem", "Thue", false, "Chia se"));
        db.sql("UPDATE files SET current_version = 2 WHERE id = ?").param(f1.id()).update();
        db.sql("INSERT INTO file_versions(file_id, version_no, minio_key, size, created_by) VALUES (?, 2, ?, 120, ?)")
                .param(f1.id()).param("users/" + an.getId() + "/objects/" + UUID.randomUUID()).param(an.getId()).update();

        BusinessException stalePub = assertThrows(BusinessException.class, () ->
                publications.decide(admin.getId(), pub.getId(), new PublicationService.DecisionRequest(true, "OK"), "127.0.0.1"));
        assertEquals(ErrorCode.CONFLICT, stalePub.getErrorCode());

        // Withdraw stale, submit current version, approve -> independent copy in SHARED
        publications.withdraw(an.getId(), pub.getId());
        var pub2 = publications.submit(an.getId(),
                new PublicationService.SubmitPublicationRequest(f1.id(), "phanmem", "Thue", false, "Ban moi"));
        var approved = publications.decide(admin.getId(), pub2.getId(), new PublicationService.DecisionRequest(true, "Duyet"), "127.0.0.1");
        assertEquals("APPROVED", approved.getStatus());
        assertNotNull(approved.getTargetFileId());

        // LIB-013: Transfer f1 & f2 from An to Binh; simulate copyObject failing on f2 first, then succeeding on retry
        var preview = transfers.preview(new TransferService.TransferPreviewReq(an.getId(), binh.getId(), null, "Nghi viec"));
        // Only f1 and f2 (READY) are included; tempIgnored (TEMPORARY) is excluded
        assertEquals(2, preview.items().size());

        StoredFile f2Entity = files.findById(f2.id()).orElseThrow();
        doNothing().when(adapter).copyObject(anyString(), anyString());
        doThrow(new BusinessException(ErrorCode.EXTERNAL_ERROR, "Simulated MinIO failure"))
                .when(adapter).copyObject(eq(f2Entity.getMinioKey()), anyString());

        var res1 = transfers.confirm(admin.getId(),
                new TransferService.TransferConfirmReq(preview.previewToken(), null, false, "Ban giao"), "127.0.0.1");
        assertEquals("PARTIAL_FAILED", res1.status());
        // f1 transferred to Binh, f2 stays owned by An
        assertEquals(binh.getId(), files.findById(f1.id()).orElseThrow().getOwnerId());
        assertEquals(an.getId(), files.findById(f2.id()).orElseThrow().getOwnerId());

        // Retry only failed item (f2) after MinIO recovers
        doNothing().when(adapter).copyObject(eq(f2Entity.getMinioKey()), anyString());
        var res2 = transfers.confirm(admin.getId(),
                new TransferService.TransferConfirmReq(null, res1.transferId(), true, "Retry"), "127.0.0.1");
        assertEquals("COMPLETED", res2.status());
        assertEquals(binh.getId(), files.findById(f2.id()).orElseThrow().getOwnerId());
        assertEquals(250L, personal.getQuotaSummary(binh.getId()).usedBytes());
        assertEquals(50L, personal.getQuotaSummary(an.getId()).usedBytes()); // only tempIgnored remains

        // Clean up the published SHARED file in phanmem so sibling tests see a clean company library
        files.deleteById(approved.getTargetFileId());
    }
}
