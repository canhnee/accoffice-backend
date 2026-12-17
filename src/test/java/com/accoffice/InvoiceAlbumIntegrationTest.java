package com.accoffice;

import com.accoffice.admin.repository.ActivityLogRepository;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.einvoice.repository.InvoiceAlbumItemRepository;
import com.accoffice.storage.MinioStorageAdapter;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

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
                        .with(req -> {
                            req.setRemoteAddr("192.0.2.88");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString()).get("data").get("accessToken").asText();
    }

    @Test
    @Transactional
    void adminCrudUserReadAndForbiddenWriteAndMinioAdapterCalls() throws Exception {
        seedUser("inv_admin", UserRole.ADMIN);
        seedUser("inv_user", UserRole.USER);
        String adminToken = login("inv_admin");
        String userToken = login("inv_user");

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

        byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        byte[] pdfBytes = "%PDF-1.4\n%test\n".getBytes(StandardCharsets.UTF_8);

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

        // ADMIN updates item and replaces image -> old image deleted
        byte[] newPngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x01, 0x02};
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
}
