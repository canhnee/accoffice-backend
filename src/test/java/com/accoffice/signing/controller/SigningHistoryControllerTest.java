package com.accoffice.signing.controller;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.signing.model.SigningHistory;
import com.accoffice.signing.repository.SigningHistoryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SigningHistoryControllerTest {

    private static UserPrincipal actor(long id, String username) {
        return new UserPrincipal(id, username, "USER", true, UUID.randomUUID());
    }

    @Test
    void createMetadataNeverUploadsFileContentToMinio() {
        SigningHistoryRepository repo = mock(SigningHistoryRepository.class);
        MinioStorageService storage = mock(MinioStorageService.class);
        JdbcClient db = mock(JdbcClient.class);
        when(repo.saveAndFlush(any(SigningHistory.class))).thenAnswer(inv -> {
            SigningHistory entity = inv.getArgument(0);
            entity.setId(101L);
            return entity;
        });

        var controller = new SigningHistoryController(repo, storage, db);
        var file = new MockMultipartFile("file", "hop-dong.pdf", "application/pdf", "%PDF-1.4".getBytes(StandardCharsets.UTF_8));

        var resJson = controller.createMetadata(
                new SigningHistoryController.CreateHistoryRequest("Ghép PDF", "hop-dong/ky:so.pdf", "2 tệp", 1234L, "application/pdf"),
                actor(7L, "ketoan")
        );
        var resMultipart = controller.create("Nén PDF", "nen.pdf", "1 tệp", null, file, actor(7L, "ketoan"));

        assertTrue(resJson.ok());
        assertEquals("hop-dong-ky-so.pdf", resJson.data().filename());
        assertFalse(resJson.data().hasFile());
        assertEquals(1234L, resJson.data().size());

        assertTrue(resMultipart.ok());
        assertFalse(resMultipart.data().hasFile());
        verifyNoInteractions(storage);
    }

    @Test
    void renameUpdatesOnlyOwnedHistoryItem() {
        SigningHistoryRepository repo = mock(SigningHistoryRepository.class);
        MinioStorageService storage = mock(MinioStorageService.class);
        JdbcClient db = mock(JdbcClient.class);

        var owned = new SigningHistory();
        owned.setId(5L);
        owned.setUserId(7L);
        owned.setTool("Nén PDF");
        owned.setFilename("cu.pdf");

        when(repo.findByIdAndUserId(5L, 7L)).thenReturn(Optional.of(owned));
        when(repo.findByIdAndUserId(5L, 9L)).thenReturn(Optional.empty());
        when(repo.saveAndFlush(any(SigningHistory.class))).thenAnswer(inv -> inv.getArgument(0));

        var controller = new SigningHistoryController(repo, storage, db);
        var updated = controller.rename(5L, new SigningHistoryController.RenameRequest("moi:2026.pdf"), actor(7L, "ketoan"));

        assertEquals("moi-2026.pdf", updated.data().filename());
        var ex = assertThrows(BusinessException.class,
                () -> controller.rename(5L, new SigningHistoryController.RenameRequest("khac.pdf"), actor(9L, "khac")));
        assertTrue(ex.getMessage().contains("Không tìm thấy"));
    }

    @Test
    void clearAllQueuesLegacyKeysIntoOutboxInsteadOfDeletingBeforeCommit() {
        SigningHistoryRepository repo = mock(SigningHistoryRepository.class);
        MinioStorageService storage = mock(MinioStorageService.class);
        JdbcClient db = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        when(db.sql(anyString())).thenReturn(spec);
        when(spec.param(any())).thenReturn(spec);
        when(spec.update()).thenReturn(1);

        var first = new SigningHistory();
        first.setId(1L);
        first.setUserId(7L);
        first.setMinioKey("signing-history/7/a.pdf");

        var second = new SigningHistory();
        second.setId(2L);
        second.setUserId(7L);
        second.setMinioKey(null);

        when(repo.findAllByUserId(7L)).thenReturn(List.of(first, second));

        var controller = new SigningHistoryController(repo, storage, db);
        controller.clearAll(actor(7L, "ketoan"));

        verify(spec).param("signing-history/7/a.pdf");
        verify(spec, times(1)).update();
        verify(repo).deleteAllInBatch(List.of(first, second));
        verifyNoInteractions(storage);
    }
}
