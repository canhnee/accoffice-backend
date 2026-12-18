package com.accoffice;

import com.accoffice.admin.repository.ActivityLogRepository;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.einvoice.repository.InvoiceAlbumItemRepository;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.StorageCleanupJob;
import com.accoffice.storage.StorageCoreService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetObjectResponse;
import okhttp3.Headers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "BOOTSTRAP_ADMIN_PASSWORD="})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class InvoiceAlbumIntegrationTest {

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired InvoiceAlbumItemRepository albumRepo;
    @Autowired ActivityLogRepository activityRepo;
    @Autowired StorageCleanupJob cleanupJob;
    @Autowired StorageCoreService storageCore;
    @Autowired JdbcClient db;
    @MockBean MinioStorageAdapter adapter;

    private static byte[] validPng() throws Exception {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] validPdf() throws java.io.IOException {
        try (var pdf = new org.apache.pdfbox.pdmodel.PDDocument()) {
            pdf.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            var out = new ByteArrayOutputStream();
            pdf.save(out);
            return out.toByteArray();
        }
    }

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
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.88");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString()).get("data").get("accessToken").asText();
    }

    @Test
    void adminCrudUserReadAndForbiddenWriteAndMinioAdapterCalls() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        seedUser("inv_admin_" + suffix, UserRole.ADMIN);
        seedUser("inv_user_" + suffix, UserRole.USER);
        String adminToken = login("inv_admin_" + suffix);
        String userToken = login("inv_user_" + suffix);

        // Unauthenticated blocked with 401
        http.perform(get("/api/einvoice/album"))
                .andExpect(status().isUnauthorized());

        // Keep INV-001 tk01 placeholder intact
        http.perform(get("/api/einvoice/tk01")
                        .param("code", "TK-001")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("TK-001"))
                .andExpect(jsonPath("$.data.status").value("READY_TO_IMPLEMENT"));

        byte[] pngBytes = validPng();
        byte[] pdfBytes = validPdf();

        MockMultipartFile metadataPart = new MockMultipartFile(
                "metadata",
                "",
                MediaType.APPLICATION_JSON_VALUE,
                json.writeValueAsBytes(Map.of(
                        "provider", "MISA meInvoice",
                        "groupName", "Hóa đơn GTGT",
                        "title", "Mẫu GTGT 01",
                        "description", "Mẫu tiêu chuẩn có logo"
                ))
        );
        MockMultipartFile imagePart = new MockMultipartFile(
                "image",
                "sample.png",
                MediaType.IMAGE_PNG_VALUE,
                pngBytes
        );
        MockMultipartFile pdfPart = new MockMultipartFile(
                "quotePdf",
                "bao-gia-misa.pdf",
                MediaType.APPLICATION_PDF_VALUE,
                pdfBytes
        );

        // USER cannot create (403)
        http.perform(multipart("/api/einvoice/album")
                        .file(metadataPart)
                        .file(imagePart)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // ADMIN creates item with image + quotePdf
        var createRes = http.perform(multipart("/api/einvoice/album")
                        .file(metadataPart)
                        .file(imagePart)
                        .file(pdfPart)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.provider").value("MISA meInvoice"))
                .andExpect(jsonPath("$.data.groupName").value("Hóa đơn GTGT"))
                .andExpect(jsonPath("$.data.title").value("Mẫu GTGT 01"))
                .andExpect(jsonPath("$.data.hasImage").value(true))
                .andExpect(jsonPath("$.data.sampleImageName").value("sample.png"))
                .andExpect(jsonPath("$.data.sampleImageMime").value("image/png"))
                .andExpect(jsonPath("$.data.hasQuotePdf").value(true))
                .andExpect(jsonPath("$.data.quotePdfName").value("bao-gia-misa.pdf"))
                .andExpect(jsonPath("$.data.quotePdfSize").value(pdfBytes.length))
                .andReturn();

        JsonNode createdData = json.readTree(createRes.getResponse().getContentAsString()).get("data");
        long itemId = createdData.get("id").asLong();

        verify(adapter, times(1)).putBytes(startsWith("einvoice-album/images/"), eq(pngBytes), eq("image/png"), anyString());
        verify(adapter, times(1)).putBytes(startsWith("einvoice-album/quotes/"), eq(pdfBytes), eq("application/pdf"), anyString());

        var storedItem = albumRepo.findById(itemId).orElseThrow();
        String originalImageKey = storedItem.getSampleImageKey();
        String pdfKey = storedItem.getQuotePdfKey();
        assertNotNull(originalImageKey);
        assertNotNull(pdfKey);

        // USER can list & filter
        http.perform(get("/api/einvoice/album")
                        .param("provider", "MISA meInvoice")
                        .param("groupName", "Hóa đơn GTGT")
                        .param("q", "tiêu chuẩn")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(itemId));

        http.perform(get("/api/einvoice/album")
                        .param("provider", "VNPT")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // USER can stream image and download quote PDF
        when(adapter.open(originalImageKey)).thenReturn(
                new GetObjectResponse(Headers.of(), "accoffice-files", "", originalImageKey, new ByteArrayInputStream(pngBytes))
        );
        when(adapter.open(pdfKey)).thenReturn(
                new GetObjectResponse(Headers.of(), "accoffice-files", "", pdfKey, new ByteArrayInputStream(pdfBytes))
        );

        http.perform(get("/api/einvoice/album/{id}/image", itemId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("image/png")))
                .andExpect(header().string("Content-Disposition", containsString("inline")))
                .andExpect(content().bytes(pngBytes));

        http.perform(get("/api/einvoice/album/{id}/quote-pdf", itemId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("application/pdf")))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(content().bytes(pdfBytes));

        // USER cannot update or delete (403)
        MockMultipartFile updateMeta = new MockMultipartFile(
                "metadata",
                "",
                MediaType.APPLICATION_JSON_VALUE,
                json.writeValueAsBytes(Map.of(
                        "provider", "MISA meInvoice",
                        "groupName", "Hóa đơn GTGT",
                        "title", "Mẫu GTGT 01 v2",
                        "description", "Bản cập nhật"
                ))
        );
        http.perform(multipart("/api/einvoice/album/{id}", itemId)
                        .file(updateMeta)
                        .with(req -> {
                            req.setMethod("PUT");
                            return req;
                        })
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        http.perform(delete("/api/einvoice/album/{id}", itemId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // ADMIN updates item and replaces image -> old image deleted after commit
        byte[] newPngBytes = validPng();
        MockMultipartFile newImagePart = new MockMultipartFile(
                "image",
                "sample-v2.png",
                MediaType.IMAGE_PNG_VALUE,
                newPngBytes
        );
        http.perform(multipart("/api/einvoice/album/{id}", itemId)
                        .file(updateMeta)
                        .file(newImagePart)
                        .with(req -> {
                            req.setMethod("PUT");
                            return req;
                        })
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Mẫu GTGT 01 v2"))
                .andExpect(jsonPath("$.data.sampleImageName").value("sample-v2.png"));

        verify(adapter, times(1)).deleteObject(originalImageKey);
        String newImageKey = albumRepo.findById(itemId).orElseThrow().getSampleImageKey();
        assertNotEquals(originalImageKey, newImageKey);

        // ADMIN deletes item -> remaining MinIO objects deleted & audit logs recorded
        http.perform(delete("/api/einvoice/album/{id}", itemId)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        verify(adapter, times(1)).deleteObject(newImageKey);
        verify(adapter, times(1)).deleteObject(pdfKey);
        assertFalse(albumRepo.findById(itemId).isPresent());

        var actions = activityRepo.findAll().stream().map(a -> a.getAction()).toList();
        assertTrue(actions.contains("CREATE_INVOICE_ALBUM"));
        assertTrue(actions.contains("UPDATE_INVOICE_ALBUM"));
        assertTrue(actions.contains("DELETE_INVOICE_ALBUM"));
    }

    @Test
    void invoiceAlbumOutboxConsistencyAndReconcileAndRetry() throws Exception {
        reset(adapter);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        seedUser("inv_cons_adm_" + suffix, UserRole.ADMIN);
        String adminToken = login("inv_cons_adm_" + suffix);

        byte[] pngBytes = validPng();
        byte[] pdfBytes = validPdf();

        MockMultipartFile meta = new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE,
                json.writeValueAsBytes(Map.of("provider", "VNPT", "groupName", "GTGT", "title", "Mau Outbox " + suffix)));
        var res = http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("image", "a.png", MediaType.IMAGE_PNG_VALUE, pngBytes))
                        .file(new MockMultipartFile("quotePdf", "q.pdf", MediaType.APPLICATION_PDF_VALUE, pdfBytes))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        long itemId = json.readTree(res.getResponse().getContentAsString()).get("data").get("id").asLong();
        var item = albumRepo.findById(itemId).orElseThrow();
        String imgKey = item.getSampleImageKey();
        String pdfKey = item.getQuotePdfKey();

        // Reconcile must recognize active album objects (not orphaned, and detected if missing in MinIO)
        when(adapter.listObjectSizes("")).thenReturn(Map.of(imgKey, (long) pngBytes.length, pdfKey, (long) pdfBytes.length));
        var reportClean = storageCore.reconcileReportOnly();
        assertFalse(reportClean.orphanedInMinioKeys().contains(imgKey));
        assertFalse(reportClean.orphanedInMinioKeys().contains(pdfKey));
        assertFalse(reportClean.missingInMinioKeys().contains(imgKey));

        when(adapter.listObjectSizes("")).thenReturn(Map.of());
        var reportMissing = storageCore.reconcileReportOnly();
        assertTrue(reportMissing.missingInMinioKeys().contains(imgKey));
        assertTrue(reportMissing.missingInMinioKeys().contains(pdfKey));

        // Update rollback (title > 200 chars violates DB constraint / validation or invalid state):
        // Simulate DB failure on update with valid new image -> old image MUST NOT be deleted, new image queued for cleanup
        MockMultipartFile tooLongTitleMeta = new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE,
                json.writeValueAsBytes(Map.of("provider", "VNPT", "groupName", "GTGT", "title", "X".repeat(256))));
        http.perform(multipart("/api/einvoice/album/{id}", itemId)
                        .file(tooLongTitleMeta)
                        .file(new MockMultipartFile("image", "b.png", MediaType.IMAGE_PNG_VALUE, pngBytes))
                        .with(req -> {
                            req.setMethod("PUT");
                            return req;
                        })
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());
        verify(adapter, never()).deleteObject(imgKey);

        // Simulate real DB rollback during update via a temporary trigger/constraint on invoice_album_items
        db.sql("ALTER TABLE invoice_album_items ADD CONSTRAINT chk_test_no_rollback_word CHECK (title <> 'TRIGGER_ROLLBACK')").update();
        try {
            MockMultipartFile rollbackMeta = new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE,
                    json.writeValueAsBytes(Map.of("provider", "VNPT", "groupName", "GTGT", "title", "TRIGGER_ROLLBACK")));
            http.perform(multipart("/api/einvoice/album/{id}", itemId)
                            .file(rollbackMeta)
                            .file(new MockMultipartFile("image", "b.png", MediaType.IMAGE_PNG_VALUE, pngBytes))
                            .with(req -> {
                                req.setMethod("PUT");
                                return req;
                            })
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isConflict());
            // Old image MUST NOT be deleted when DB rolled back!
            verify(adapter, never()).deleteObject(imgKey);
            // New uploaded object was queued in library_cleanup on rollback
            Integer queued = db.sql("SELECT COUNT(*) FROM library_cleanup WHERE object_key LIKE 'einvoice-album/images/%'")
                    .query(Integer.class).single();
            assertTrue(queued != null && queued >= 1);
            cleanupJob.processOutboxBatch();
            // Active imgKey is still referenced, so processOutboxBatch must NOT delete it
            verify(adapter, never()).deleteObject(imgKey);
        } finally {
            db.sql("ALTER TABLE invoice_album_items DROP CONSTRAINT IF EXISTS chk_test_no_rollback_word").update();
        }

        // Delete succeeds in DB even when MinIO fails transiently -> outbox retains keys and retries later
        doThrow(new RuntimeException("MinIO down")).when(adapter).deleteObject(anyString());
        http.perform(delete("/api/einvoice/album/{id}", itemId)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        assertFalse(albumRepo.findById(itemId).isPresent());
        Integer pendingCleanup = db.sql("SELECT COUNT(*) FROM library_cleanup WHERE object_key IN (?, ?)")
                .param(imgKey).param(pdfKey).query(Integer.class).single();
        assertEquals(2, pendingCleanup);

        // Retry after MinIO recovers (force remove_after <= now for test)
        db.sql("UPDATE library_cleanup SET remove_after = now() - interval '1 second' WHERE object_key IN (?, ?)")
                .param(imgKey).param(pdfKey).update();
        doNothing().when(adapter).deleteObject(anyString());
        int retried = cleanupJob.processOutboxBatch();
        assertTrue(retried >= 2);
        verify(adapter, times(2)).deleteObject(imgKey);
        verify(adapter, times(2)).deleteObject(pdfKey);

        // Idempotent second run
        assertEquals(0, cleanupJob.processOutboxBatch());
    }

    @Test
    void rejectsInvalidPdfAndFakeImagesBeforeMinioUpload() throws Exception {
        reset(adapter);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        seedUser("inv_val_adm_" + suffix, UserRole.ADMIN);
        String adminToken = login("inv_val_adm_" + suffix);

        MockMultipartFile meta = new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE,
                json.writeValueAsBytes(Map.of("provider", "BKAV", "groupName", "GTGT", "title", "Test Validation")));

        byte[] pdf = validPdf();
        var cut = new ByteArrayOutputStream();
        cut.write(pdf, 0, 40);
        cut.write(pdf, pdf.length - 48, 48);
        for (var broken : java.util.List.of(
                new MockMultipartFile("quotePdf", "cut.pdf", "application/pdf", cut.toByteArray()),
                new MockMultipartFile("image", "cut.webp", "image/webp",
                        "RIFF1234WEBPVP8L".getBytes(StandardCharsets.US_ASCII)))) {
            http.perform(multipart("/api/einvoice/album").file(meta).file(broken)
                    .header("Authorization", "Bearer " + adminToken)).andExpect(status().isBadRequest());
        }

        // 1. TXT renamed to .pdf -> 400 and no MinIO putBytes
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("quotePdf", "invalid.pdf", MediaType.APPLICATION_PDF_VALUE,
                                "plain text disguised as pdf".getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        // 2. Truncated PDF -> 400
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("quotePdf", "trunc.pdf", MediaType.APPLICATION_PDF_VALUE,
                                "%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\n".getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        // 3. Fake PNG (text content) -> 400
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("image", "fake.png", MediaType.IMAGE_PNG_VALUE,
                                "not a png".getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        // 4. PNG bytes with .jpg extension/MIME -> 400
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("image", "mismatch.jpg", MediaType.IMAGE_JPEG_VALUE, validPng()))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        // 5. Empty 0-byte PDF -> 400
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("quotePdf", "empty.pdf", MediaType.APPLICATION_PDF_VALUE, new byte[0]))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        // 6. Personal storage save-result also rejects fake PDF
        http.perform(multipart("/api/me/files/save-result")
                        .file(new MockMultipartFile("file", "fake-sign.pdf", MediaType.APPLICATION_PDF_VALUE,
                                "not pdf".getBytes(StandardCharsets.UTF_8)))
                        .param("fileName", "fake-sign.pdf")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        verify(adapter, never()).putBytes(anyString(), any(), anyString(), anyString());

        // A real 2x2 WebP encoded by Chromium.
        byte[] webpBytes = java.util.Base64.getDecoder().decode("UklGRgYCAABXRUJQVlA4WAoAAAAgAAAAAQAAAQAASUNDUMgBAAAAAAHIAAAAAAQwAABtbnRyUkdCIFhZWiAH4AABAAEAAAAAAABhY3NwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAA9tYAAQAAAADTLQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAlkZXNjAAAA8AAAACRyWFlaAAABFAAAABRnWFlaAAABKAAAABRiWFlaAAABPAAAABR3dHB0AAABUAAAABRyVFJDAAABZAAAAChnVFJDAAABZAAAAChiVFJDAAABZAAAAChjcHJ0AAABjAAAADxtbHVjAAAAAAAAAAEAAAAMZW5VUwAAAAgAAAAcAHMAUgBHAEJYWVogAAAAAAAAb6IAADj1AAADkFhZWiAAAAAAAABimQAAt4UAABjaWFlaIAAAAAAAACSgAAAPhAAAts9YWVogAAAAAAAA9tYAAQAAAADTLXBhcmEAAAAAAAQAAAACZmYAAPKnAAANWQAAE9AAAApbAAAAAAAAAABtbHVjAAAAAAAAAAEAAAAMZW5VUwAAACAAAAAcAEcAbwBvAGcAbABlACAASQBuAGMALgAgADIAMAAxADZWUDggGAAAADABAJ0BKgIAAgABQCYlpAADcAD+/TZoAA==");
        http.perform(multipart("/api/einvoice/album")
                        .file(meta)
                        .file(new MockMultipartFile("image", "ok.webp", "image/webp", webpBytes))
                        .file(new MockMultipartFile("quotePdf", "ok.pdf", MediaType.APPLICATION_PDF_VALUE, validPdf()))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        verify(adapter, times(2)).putBytes(anyString(), any(), anyString(), anyString());
    }
}
