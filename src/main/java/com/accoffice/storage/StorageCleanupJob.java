package com.accoffice.storage;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Component
@RequiredArgsConstructor
public class StorageCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(StorageCleanupJob.class);

    private final MinioStorageAdapter adapter;
    private final JdbcClient db;
    private final TransactionTemplate tx;

    @Scheduled(fixedDelay = 300000)
    public void cleanup() {
        sweepExpiredCompanyUploads();
        processOutboxBatch();
    }

    /**
     * Sweeps stale company staging uploads (> 2 hours). Strictly scoped to SHARED/INTERNAL
     * so PERSONAL upload sessions (24h TTL) are never touched.
     */
    public int sweepExpiredCompanyUploads() {
        Integer deleted = tx.execute(status -> db.sql("""
                DELETE FROM files
                WHERE id IN (
                    SELECT id FROM files
                    WHERE scope IN ('SHARED', 'INTERNAL')
                      AND status = 'UPLOADING'
                      AND ready = FALSE
                      AND created_at < now() - interval '2 hours'
                    ORDER BY created_at ASC
                    LIMIT 100
                    FOR UPDATE SKIP LOCKED
                )
                """).update());
        return deleted != null ? deleted : 0;
    }

    /**
     * Processes up to 100 due objects from library_cleanup. Each item runs outside a shared
     * MinIO+DB transaction so one failing MinIO delete never rolls back other items.
     */
    public int processOutboxBatch() {
        List<String> keys = db.sql("""
                SELECT object_key FROM library_cleanup
                WHERE remove_after <= now()
                ORDER BY remove_after ASC
                LIMIT 100
                """).query(String.class).list();

        int deletedCount = 0;
        for (String key : keys) {
            boolean stillReferenced = Boolean.TRUE.equals(db.sql("""
                    SELECT EXISTS(
                        SELECT 1 FROM files
                        WHERE minio_key = ?
                          AND (
                            status IN ('READY', 'TEMPORARY', 'TRASH')
                            OR (scope IN ('SHARED', 'INTERNAL') AND status = 'UPLOADING' AND created_at > now() - interval '2 hours')
                            OR (scope = 'PERSONAL' AND status = 'UPLOADING' AND created_at > now() - interval '24 hours')
                          )
                    ) OR EXISTS(
                        SELECT 1 FROM templates WHERE minio_key = ?
                    ) OR EXISTS(
                        SELECT 1 FROM signing_history WHERE minio_key = ?
                    ) OR EXISTS(
                        SELECT 1 FROM invoice_album_items
                        WHERE sample_image_key = ? OR quote_pdf_key = ?
                    )
                    """).param(key).param(key).param(key).param(key).param(key).query(Boolean.class).single());

            if (stillReferenced) {
                tx.executeWithoutResult(s ->
                        db.sql("DELETE FROM library_cleanup WHERE object_key = ?").param(key).update());
                continue;
            }

            try {
                adapter.deleteObject(key);
                tx.executeWithoutResult(s ->
                        db.sql("DELETE FROM library_cleanup WHERE object_key = ?").param(key).update());
                deletedCount++;
            } catch (RuntimeException ex) {
                log.warn("Không thể xóa object MinIO {} trong chu kỳ dọn dẹp, sẽ thử lại sau 10 phút: {}", key, ex.getMessage());
                tx.executeWithoutResult(s -> db.sql(
                        "UPDATE library_cleanup SET remove_after = now() + interval '10 minutes' WHERE object_key = ?")
                        .param(key).update());
            }
        }
        return deletedCount;
    }

    public void enqueueCleanup(String objectKey, int delayHours) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        if (delayHours <= 0) {
            db.sql("INSERT INTO library_cleanup(object_key, remove_after) VALUES (?, now()) ON CONFLICT (object_key) DO NOTHING")
                    .param(objectKey)
                    .update();
        } else {
            db.sql("INSERT INTO library_cleanup(object_key, remove_after) VALUES (?, now() + make_interval(hours => ?)) ON CONFLICT (object_key) DO NOTHING")
                    .param(objectKey)
                    .param(delayHours)
                    .update();
        }
    }

    public void enqueueCleanupInNewTx(String objectKey, int delayHours) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        PlatformTransactionManager tm = tx.getTransactionManager();
        if (tm != null) {
            TransactionTemplate requiresNew = new TransactionTemplate(tm);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            requiresNew.executeWithoutResult(status -> enqueueCleanup(objectKey, delayHours));
        } else {
            enqueueCleanup(objectKey, delayHours);
        }
    }

    public void enqueueCleanupOnRollback(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        enqueueCleanupInNewTx(objectKey, 0);
                    }
                }
            });
        }
    }

    public void deleteCommittedKeysBestEffort(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            try {
                adapter.deleteObject(key);
                tx.executeWithoutResult(s ->
                        db.sql("DELETE FROM library_cleanup WHERE object_key = ?").param(key).update());
            } catch (RuntimeException ex) {
                log.warn("Không thể xóa ngay object MinIO {} sau khi commit, giữ trong outbox để thử lại: {}", key, ex.getMessage());
                tx.executeWithoutResult(s -> db.sql(
                        "UPDATE library_cleanup SET remove_after = now() + interval '10 minutes' WHERE object_key = ?")
                        .param(key).update());
            }
        }
    }
}
