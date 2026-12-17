package com.accoffice.library.service;

import com.accoffice.common.security.JwtTokenProvider;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FileCleanupTest {

    private static TransactionTemplate immediateTx() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                action.accept(mock(TransactionStatus.class));
            }
        };
    }

    @Test
    void cleanupIsolatesSingleFailureAndReschedulesWithoutStoppingBatch() {
        StoredFileRepository repo = mock(StoredFileRepository.class);
        MinioStorageService storage = mock(MinioStorageService.class);
        JdbcClient db = mock(JdbcClient.class);

        StoredFile stale = new StoredFile();
        stale.setId(99L);
        stale.setMinioKey("staging/stale-99");
        when(repo.findTop100ByReadyFalseAndCreatedAtBefore(any(OffsetDateTime.class))).thenReturn(List.of(stale));

        var selectKeysSpec = mock(JdbcClient.StatementSpec.class);
        var selectKeysResult = mock(JdbcClient.MappedQuerySpec.class);
        when(db.sql(contains("SELECT object_key FROM library_cleanup"))).thenReturn(selectKeysSpec);
        when(selectKeysSpec.query(String.class)).thenReturn(selectKeysResult);
        when(selectKeysResult.list()).thenReturn(List.of("library/a", "library/b", "library/active"));

        var existsSpec = mock(JdbcClient.StatementSpec.class);
        var existsResult = mock(JdbcClient.MappedQuerySpec.class);
        when(db.sql(contains("SELECT EXISTS"))).thenReturn(existsSpec);
        when(existsSpec.param(any())).thenReturn(existsSpec);
        when(existsSpec.query(Boolean.class)).thenReturn(existsResult);
        when(existsResult.single()).thenReturn(false, false, true);

        var deleteSpec = mock(JdbcClient.StatementSpec.class);
        when(db.sql(contains("DELETE FROM library_cleanup"))).thenReturn(deleteSpec);
        when(deleteSpec.param(any())).thenReturn(deleteSpec);
        when(deleteSpec.update()).thenReturn(1);

        var retrySpec = mock(JdbcClient.StatementSpec.class);
        when(db.sql(contains("UPDATE library_cleanup SET remove_after"))).thenReturn(retrySpec);
        when(retrySpec.param(any())).thenReturn(retrySpec);
        when(retrySpec.update()).thenReturn(1);

        doThrow(new IllegalStateException("MinIO unavailable")).when(storage).deleteObject("library/a");
        doNothing().when(storage).deleteObject("library/b");

        var service = new FileService(repo, storage, mock(ApplicationEventPublisher.class), db, mock(BankDirectory.class), immediateTx());
        assertDoesNotThrow(service::cleanup);

        // Stale uploading record deleted
        verify(repo).delete(stale);
        // library/a failed -> rescheduled for retry, not deleted from outbox
        verify(retrySpec).param("library/a");
        verify(retrySpec).update();
        // library/b succeeded even though library/a failed
        verify(storage).deleteObject("library/b");
        verify(deleteSpec).param("library/b");
        // library/active is still referenced by active file -> never deleted from MinIO, only removed from outbox
        verify(storage, never()).deleteObject("library/active");
        verify(deleteSpec).param("library/active");
        verify(deleteSpec, times(2)).update();

        // Running cleanup again with empty queue is safe and idempotent
        when(repo.findTop100ByReadyFalseAndCreatedAtBefore(any(OffsetDateTime.class))).thenReturn(List.of());
        when(selectKeysResult.list()).thenReturn(List.of());
        assertDoesNotThrow(service::cleanup);
    }

    @Test
    void minioDeleteObjectTreatsNoSuchKeyAsIdempotentSuccess() throws Exception {
        MinioClient client = mock(MinioClient.class);
        ErrorResponse error = mock(ErrorResponse.class);
        when(error.code()).thenReturn("NoSuchKey");
        ErrorResponseException noSuchKey = mock(ErrorResponseException.class);
        when(noSuchKey.errorResponse()).thenReturn(error);

        doThrow(noSuchKey).when(client).removeObject(any(RemoveObjectArgs.class));
        var storage = new MinioStorageService(client, "accoffice-files");

        assertDoesNotThrow(() -> storage.deleteObject("library/missing-key"));
    }

    @Test
    void jwtTokenProviderFailsFastInProductionWithoutSecretAndAllowsDevRandom() {
        JdbcClient db = mock(JdbcClient.class);
        var prodEnv = new MockEnvironment().withProperty("DEV_LOGIN_ENABLED", "false");
        assertThrows(IllegalStateException.class,
                () -> new JwtTokenProvider("", 60000L, 120000L, db, prodEnv));

        var devEnv = new MockEnvironment().withProperty("DEV_LOGIN_ENABLED", "true");
        assertDoesNotThrow(() -> new JwtTokenProvider("", 60000L, 120000L, db, devEnv));
    }
}
