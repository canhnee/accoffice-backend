package com.accoffice.storage;

import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class StorageCoreService {

    public record ReconciliationReport(
            int dbMissingOnMinio,
            int minioOrphanedCount,
            List<String> missingInMinioKeys,
            List<String> orphanedInMinioKeys
    ) {}

    private final MinioStorageAdapter adapter;
    private final StoredFileRepository files;
    private final StorageCleanupJob cleanupJob;
    private final JdbcClient db;

    public void ensureBucketExists() {
        adapter.ensureBucketExists();
    }

    public String presignCompanyPut(String objectKey, int expiryMinutes) {
        return adapter.presignPutUrl(objectKey, expiryMinutes);
    }

    public MinioStorageAdapter.ObjectStat verifyAndCopy(String staging, String destination, long expectedSize) {
        return adapter.verifyAndCopy(staging, destination, expectedSize);
    }

    public InputStream openObject(String objectKey) {
        return adapter.open(objectKey);
    }

    public void enqueueCleanup(String objectKey, int delayHours) {
        cleanupJob.enqueueCleanup(objectKey, delayHours);
    }

    @Transactional
    public StoredFile storeCompanyTemplate(String displayName, byte[] docxBytes, Long createdBy) {
        String key = "templates/" + UUID.randomUUID() + ".docx";
        adapter.putBytes(
                key,
                docxBytes,
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "Không lưu được mẫu Word."
        );
        cleanupJob.enqueueCleanupOnRollback(key);
        try {
            var file = new StoredFile();
            file.setSection("templates");
            file.setPrefixPath("");
            String safeName = displayName.toLowerCase().endsWith(".docx")
                    ? displayName
                    : (displayName.length() > 250 ? displayName.substring(0, 250) : displayName) + ".docx";
            file.setName(safeName);
            file.setMime("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            file.setSize(docxBytes.length);
            file.setMinioKey(key);
            file.setInternal(false);
            file.setReady(true);
            file.setScope("SHARED");
            file.setOwnerId(null);
            file.setStatus("READY");
            file.setCurrentVersion(1);
            file.setSourceModule("DOC");
            file.setCreatedBy(createdBy);
            return files.saveAndFlush(file);
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                cleanupJob.enqueueCleanupInNewTx(key, 0);
            }
            throw ex;
        }
    }

    public void deleteObjectBestEffort(String key) {
        adapter.deleteObject(key);
    }

    public ReconciliationReport reconcileReportOnly() {
        List<String> dbActiveKeys = new ArrayList<>(db.sql("""
                SELECT minio_key FROM files WHERE status IN ('READY', 'TEMPORARY', 'TRASH')
                """).query(String.class).list());
        dbActiveKeys.addAll(db.sql("""
                SELECT sample_image_key FROM invoice_album_items
                WHERE sample_image_key IS NOT NULL AND sample_image_key <> ''
                UNION
                SELECT quote_pdf_key FROM invoice_album_items
                WHERE quote_pdf_key IS NOT NULL AND quote_pdf_key <> ''
                """).query(String.class).list());

        Set<String> validKeys = new LinkedHashSet<>(dbActiveKeys);
        validKeys.addAll(db.sql("SELECT minio_key FROM files WHERE status = 'UPLOADING'").query(String.class).list());
        validKeys.addAll(db.sql("SELECT minio_key FROM templates").query(String.class).list());
        validKeys.addAll(db.sql("SELECT minio_key FROM signing_history WHERE minio_key IS NOT NULL").query(String.class).list());
        validKeys.addAll(db.sql("SELECT object_key FROM library_cleanup").query(String.class).list());

        Map<String, Long> minioObjects = adapter.listObjectSizes("");
        List<String> missingInMinio = new ArrayList<>();
        for (String key : dbActiveKeys) {
            if (!minioObjects.containsKey(key)) {
                missingInMinio.add(key);
            }
        }
        List<String> orphaned = new ArrayList<>();
        for (String key : minioObjects.keySet()) {
            if (!validKeys.contains(key)) {
                orphaned.add(key);
            }
        }
        return new ReconciliationReport(missingInMinio.size(), orphaned.size(), missingInMinio, orphaned);
    }
}
