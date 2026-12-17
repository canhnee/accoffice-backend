package com.accoffice.storage;

import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.signing.model.SigningHistory;
import com.accoffice.signing.repository.SigningHistoryRepository;
import com.accoffice.storage.model.FileVersion;
import com.accoffice.storage.model.StorageEvent;
import com.accoffice.storage.model.StorageQuota;
import com.accoffice.storage.repository.FileVersionRepository;
import com.accoffice.storage.repository.StorageEventRepository;
import com.accoffice.storage.repository.StorageQuotaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Migrates legacy signing_history records that hold a physical minio_key into PERSONAL storage
 * after V8 tables (folders, storage_quotas, file_versions) exist. Metadata-only rows keep file_id = NULL.
 * Idempotent across repeated executions and verifies MinIO object existence via statObject.
 */
@Service
@RequiredArgsConstructor
public class SigningHistoryMigrationService {

    private static final Logger log = LoggerFactory.getLogger(SigningHistoryMigrationService.class);

    public record MigrationResult(
            int totalCandidates,
            int migratedCount,
            int skippedMetadataOnly,
            int missingObjectCount,
            long migratedBytes,
            List<String> missingObjectKeys
    ) {}

    private final SigningHistoryRepository histories;
    private final StoredFileRepository files;
    private final FileVersionRepository versions;
    private final StorageQuotaRepository quotas;
    private final StorageEventRepository events;
    private final MinioStorageAdapter adapter;
    private final JdbcClient db;
    private final ObjectMapper mapper;

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        try {
            migratePendingSigningHistory();
        } catch (Exception ex) {
            log.warn("Không thể chạy chuyển tiếp lịch sử ký khi khởi động (sẽ bỏ qua nếu MinIO chưa sẵn sàng): {}", ex.getMessage());
        }
    }

    @Transactional
    public MigrationResult migratePendingSigningHistory() {
        List<SigningHistory> pending = histories.findAll().stream()
                .filter(h -> h.getFileId() == null)
                .toList();

        int candidates = 0;
        int migrated = 0;
        int skippedMeta = 0;
        int missing = 0;
        long totalBytes = 0;
        List<String> missingKeys = new ArrayList<>();

        for (SigningHistory h : pending) {
            if (h.getMinioKey() == null || h.getMinioKey().isBlank()) {
                skippedMeta++;
                continue;
            }
            candidates++;

            // Already exists in files? Link idempotently without double-counting quota
            var existingFileId = db.sql("SELECT id FROM files WHERE minio_key = ?")
                    .param(h.getMinioKey())
                    .query(Long.class)
                    .optional();
            if (existingFileId.isPresent()) {
                h.setFileId(existingFileId.get());
                histories.save(h);
                continue;
            }

            MinioStorageAdapter.ObjectStat stat;
            try {
                if (!adapter.exists(h.getMinioKey())) {
                    missing++;
                    missingKeys.add(h.getMinioKey());
                    continue;
                }
                stat = adapter.statObject(h.getMinioKey());
            } catch (RuntimeException ex) {
                missing++;
                missingKeys.add(h.getMinioKey());
                continue;
            }

            long actualSize = stat.size() >= 0 ? stat.size() : Math.max(0L, h.getSize());
            String uniqueName = resolveUniqueRootName(h.getUserId(), h.getFilename());

            StoredFile file = new StoredFile();
            file.setSection("signing");
            file.setPrefixPath("");
            file.setFolderId(null);
            file.setName(uniqueName);
            file.setMime(h.getMime() != null && !h.getMime().isBlank() ? h.getMime() : "application/pdf");
            file.setSize(actualSize);
            file.setMinioKey(h.getMinioKey());
            file.setInternal(true);
            file.setReady(true);
            file.setScope("PERSONAL");
            file.setOwnerId(h.getUserId());
            file.setStatus("READY");
            file.setCurrentVersion(1);
            file.setSourceModule("SIGN");
            file.setCreatedBy(h.getUserId());
            file.setCreatedAt(h.getCreatedAt());
            file = files.saveAndFlush(file);

            FileVersion v1 = new FileVersion();
            v1.setFileId(file.getId());
            v1.setVersionNo(1);
            v1.setMinioKey(file.getMinioKey());
            v1.setSize(actualSize);
            v1.setCreatedBy(h.getUserId());
            v1.setCreatedAt(h.getCreatedAt());
            versions.saveAndFlush(v1);

            StorageQuota quota = quotas.findLockedByUserId(h.getUserId()).orElseGet(() -> {
                StorageQuota q = new StorageQuota();
                q.setUserId(h.getUserId());
                return quotas.saveAndFlush(q);
            });
            quota.setUsedBytes(quota.getUsedBytes() + actualSize);
            quotas.save(quota);

            StorageEvent ev = new StorageEvent();
            ev.setFileId(file.getId());
            ev.setActorId(h.getUserId());
            ev.setEventType("MIGRATED_FROM_SIGNING_HISTORY");
            ev.setDetailJson(mapper.valueToTree(Map.of("signingHistoryId", h.getId(), "size", actualSize)));
            events.save(ev);

            h.setFileId(file.getId());
            histories.save(h);
            migrated++;
            totalBytes += actualSize;
        }

        return new MigrationResult(candidates, migrated, skippedMeta, missing, totalBytes, missingKeys);
    }

    private String resolveUniqueRootName(Long ownerId, String rawName) {
        String base = (rawName == null || rawName.isBlank()) ? "file.pdf" : rawName.strip();
        String name = base;
        int idx = 1;
        while (Boolean.TRUE.equals(db.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM files
                    WHERE owner_id = ? AND scope = 'PERSONAL' AND status IN ('READY', 'TEMPORARY')
                      AND COALESCE(folder_id, 0) = 0 AND LOWER(name) = LOWER(?)
                )
                """).param(ownerId).param(name).query(Boolean.class).single())) {
            int dot = base.lastIndexOf('.');
            if (dot > 0) {
                name = base.substring(0, dot) + " (" + idx + ")" + base.substring(dot);
            } else {
                name = base + " (" + idx + ")";
            }
            idx++;
        }
        return name;
    }
}
