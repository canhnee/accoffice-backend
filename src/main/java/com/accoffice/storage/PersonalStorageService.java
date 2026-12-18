package com.accoffice.storage;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.storage.model.FileVersion;
import com.accoffice.storage.model.PersonalFolder;
import com.accoffice.storage.model.StorageEvent;
import com.accoffice.storage.model.StorageQuota;
import com.accoffice.storage.model.UploadSession;
import com.accoffice.storage.repository.FileVersionRepository;
import com.accoffice.storage.repository.PersonalFolderRepository;
import com.accoffice.storage.repository.StorageEventRepository;
import com.accoffice.storage.repository.StorageQuotaRepository;
import com.accoffice.storage.repository.UploadSessionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PersonalStorageService {

    public static final long DEFAULT_QUOTA_BYTES = 10L * 1024 * 1024 * 1024; // 10 GiB
    public static final long MAX_SINGLE_FILE_BYTES = 5L * 1024 * 1024 * 1024; // 5 GiB
    private static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "msi", "bat", "cmd", "ps1", "sh", "vbs", "js", "jse", "jar", "dll", "scr", "com", "pif", "hta"
    );

    public record QuotaBreakdown(long docs, long drafts, long generated, long temp, long trash) {}
    public record QuotaSummary(long quotaBytes, long usedBytes, long reservedBytes, long remainingBytes, QuotaBreakdown breakdown) {}
    public record FolderDto(Long id, Long parentId, String name, String path, String status, OffsetDateTime updatedAt, OffsetDateTime deletedAt, OffsetDateTime purgeAfter) {}
    public record PersonalFileDto(
            Long id, Long folderId, String folderPath, String name, String mime, long size,
            String status, int currentVersion, String sourceModule, JsonNode metadataJson,
            OffsetDateTime expiresAt, OffsetDateTime deletedAt, OffsetDateTime purgeAfter, OffsetDateTime createdAt
    ) {}
    public record PersonalFilePage(List<PersonalFileDto> items, long totalElements, int totalPages) {}
    public record CreateUploadRequest(Long folderId, String fileName, String mime, long size, String retention, String sourceModule, String conflictPolicy) {}
    public record UploadSessionResponse(UUID uploadId, String uploadUrl, Long fileId, OffsetDateTime expiresAt, boolean alreadyCompleted, PersonalFileDto completedFile) {}
    public record UpdateFileRequest(Long folderId, boolean moveToRoot, String name, Boolean keepPermanent) {}
    public record TrashMoveRequest(List<Long> fileIds, List<Long> folderIds) {}
    public record RestoreRequest(Long targetFolderId, boolean toRoot, String conflictPolicy) {}
    public record CleanupPreviewItem(Long fileId, String name, int version, long size, String status) {}
    public record CleanupPreviewResponse(String confirmationToken, OffsetDateTime expiresAt, List<CleanupPreviewItem> items, long estimatedFreedBytes) {}
    public record CleanupConfirmResponse(int deletedCount, long actualFreedBytes, List<Long> failedFileIds) {}
    public record TrashListResponse(List<FolderDto> folders, List<PersonalFileDto> files, long totalElements, int totalPages) {}
    public record DocDraftRequest(Long id, Long templateId, String title, Long folderId, JsonNode payload) {}

    private final StoredFileRepository files;
    private final PersonalFolderRepository folders;
    private final FileVersionRepository versions;
    private final StorageQuotaRepository quotas;
    private final UploadSessionRepository uploadSessions;
    private final StorageEventRepository events;
    private final MinioStorageAdapter adapter;
    private final StorageCleanupJob cleanupJob;
    private final JdbcClient db;
    private final ObjectMapper mapper;
    private final PlatformTransactionManager txManager;

    @Value("${app.storage.auto-purge-enabled:false}")
    private boolean autoPurgeEnabled;

    public long getDefaultQuotaBytes() {
        return db.sql("SELECT (value_json::text)::bigint FROM system_settings WHERE setting_key = 'default_storage_quota_bytes'")
                .query(Long.class)
                .optional()
                .orElse(DEFAULT_QUOTA_BYTES);
    }

    @Transactional
    public StorageQuota ensureQuotaLocked(Long userId) {
        return quotas.findLockedByUserId(userId).orElseGet(() -> {
            StorageQuota q = new StorageQuota();
            q.setUserId(userId);
            q.setQuotaBytes(getDefaultQuotaBytes());
            q.setUsedBytes(0L);
            q.setReservedBytes(0L);
            q.setUpdatedAt(OffsetDateTime.now());
            return quotas.saveAndFlush(q);
        });
    }

    @Transactional
    public QuotaSummary getQuotaSummary(Long userId) {
        StorageQuota q = ensureQuotaLocked(userId);
        long remaining = Math.max(0L, q.getQuotaBytes() - q.getUsedBytes() - q.getReservedBytes());

        long docs = 0, drafts = 0, generated = 0, temp = 0, trash = 0;
        var rows = db.sql("""
                SELECT status, COALESCE(source_module, 'LIB') AS src, COALESCE(SUM(size), 0) AS bytes
                FROM files
                WHERE owner_id = ? AND scope = 'PERSONAL' AND status IN ('READY', 'TEMPORARY', 'TRASH')
                GROUP BY status, COALESCE(source_module, 'LIB')
                """).param(userId).query((rs, rowNum) -> new Object[]{
                rs.getString("status"), rs.getString("src"), rs.getLong("bytes")
        }).list();

        for (Object[] r : rows) {
            String status = (String) r[0];
            String src = (String) r[1];
            long bytes = (Long) r[2];
            if ("TRASH".equals(status)) {
                trash += bytes;
            } else if ("TEMPORARY".equals(status)) {
                temp += bytes;
            } else if ("DOC_DRAFT".equals(src)) {
                drafts += bytes;
            } else if ("DOC".equals(src) || "SIGN".equals(src) || "INV".equals(src)) {
                generated += bytes;
            } else {
                docs += bytes;
            }
        }
        return new QuotaSummary(q.getQuotaBytes(), q.getUsedBytes(), q.getReservedBytes(), remaining,
                new QuotaBreakdown(docs, drafts, generated, temp, trash));
    }

    public List<FolderDto> listFolders(Long userId) {
        return folders.findByOwnerIdAndScopeAndStatusOrderByPathAsc(userId, "PERSONAL", "READY")
                .stream().map(this::toFolderDto).toList();
    }

    @Transactional
    public FolderDto createFolder(Long userId, Long parentId, String rawName) {
        String name = validateCleanName(rawName, "Tên thư mục không hợp lệ.");
        String parentPath = "";
        if (parentId != null) {
            PersonalFolder parent = folders.findByIdAndOwnerIdAndScope(parentId, userId, "PERSONAL")
                    .filter(f -> "READY".equals(f.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục cha."));
            parentPath = parent.getPath();
        }
        if (folders.findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(userId, "PERSONAL", "READY", parentId, name).isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Thư mục cùng tên đã tồn tại.");
        }
        String path = parentPath.isEmpty() ? name : parentPath + "/" + name;
        PersonalFolder folder = new PersonalFolder();
        folder.setOwnerId(userId);
        folder.setScope("PERSONAL");
        folder.setParentId(parentId);
        folder.setName(name);
        folder.setPath(path);
        folder.setStatus("READY");
        folder = folders.saveAndFlush(folder);
        return toFolderDto(folder);
    }

    @Transactional
    public FolderDto updateFolder(Long userId, Long folderId, Long newParentId, boolean moveToRoot, String rawName) {
        PersonalFolder folder = folders.findLockedByIdAndOwnerId(folderId, userId)
                .filter(f -> "READY".equals(f.getStatus()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục."));

        Long targetParentId = moveToRoot ? null : (newParentId != null ? newParentId : folder.getParentId());
        String targetName = rawName != null ? validateCleanName(rawName, "Tên thư mục không hợp lệ.") : folder.getName();

        String parentPath = "";
        if (targetParentId != null) {
            if (targetParentId.equals(folderId)) {
                throw new BusinessException(ErrorCode.CONFLICT, "Không thể chuyển thư mục vào chính nó.");
            }
            PersonalFolder parent = folders.findByIdAndOwnerIdAndScope(targetParentId, userId, "PERSONAL")
                    .filter(f -> "READY".equals(f.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục đích."));
            if (parent.getPath().equals(folder.getPath()) || parent.getPath().startsWith(folder.getPath() + "/")) {
                throw new BusinessException(ErrorCode.CONFLICT, "Không thể chuyển thư mục vào thư mục con của nó.");
            }
            parentPath = parent.getPath();
        }

        var conflict = folders.findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(
                userId, "PERSONAL", "READY", targetParentId, targetName);
        if (conflict.isPresent() && !conflict.get().getId().equals(folderId)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Đã có thư mục trùng tên ở đích.");
        }

        String oldPath = folder.getPath();
        String newPath = parentPath.isEmpty() ? targetName : parentPath + "/" + targetName;
        folder.setParentId(targetParentId);
        folder.setName(targetName);
        folder.setPath(newPath);
        folder.setUpdatedAt(OffsetDateTime.now());
        folders.saveAndFlush(folder);

        if (!oldPath.equals(newPath)) {
            List<PersonalFolder> descendants = folders.findByOwnerIdAndScopeAndPathStartingWith(userId, "PERSONAL", oldPath + "/");
            for (PersonalFolder d : descendants) {
                d.setPath(newPath + d.getPath().substring(oldPath.length()));
                d.setUpdatedAt(OffsetDateTime.now());
            }
            folders.saveAll(descendants);
        }
        return toFolderDto(folder);
    }

    public PersonalFilePage listFiles(Long userId, Long folderId, String status, String sourceModule, String q, int page, int size) {
        return fileWindow(userId, folderId, status, sourceModule, q, page, size, 0, 0);
    }

    private PersonalFilePage fileWindow(Long userId, Long folderId, String status, String sourceModule, String q,
                                        int page, int size, long leadingCount, int leadingOnPage) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(size, 1), 100);

        StringBuilder where = new StringBuilder(" WHERE f.scope = 'PERSONAL' AND f.owner_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(userId);

        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            if ("TRASH_AND_PURGING".equalsIgnoreCase(status)) {
                where.append(" AND f.status IN ('TRASH', 'PURGING')");
            } else {
                where.append(" AND f.status = ?");
                params.add(status.toUpperCase(Locale.ROOT));
            }
        } else {
            where.append(" AND f.status IN ('READY', 'TEMPORARY')");
        }
        if (folderId != null) {
            if (folderId == 0L) {
                where.append(" AND f.folder_id IS NULL");
            } else {
                where.append(" AND f.folder_id = ?");
                params.add(folderId);
            }
        }
        if (sourceModule != null && !sourceModule.isBlank()) {
            String normalizedSource = sourceModule.strip().toUpperCase(Locale.ROOT);
            if ("GENERATED".equals(normalizedSource)) {
                where.append(" AND f.source_module IN ('DOC', 'SIGN', 'INV')");
            } else {
                where.append(" AND f.source_module = ?");
                params.add(normalizedSource);
            }
        }
        if (q != null && !q.isBlank()) {
            String escaped = q.strip().toLowerCase(Locale.ROOT)
                    .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            where.append(" AND LOWER(f.name) LIKE ? ESCAPE '\\'");
            params.add("%" + escaped + "%");
        }

        var countSpec = db.sql("SELECT COUNT(*) FROM files f" + where);
        for (Object p : params) countSpec = countSpec.param(p);
        long total = countSpec.query(Long.class).single();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);

        var listSpec = db.sql("""
                SELECT f.id, f.folder_id, COALESCE(d.path, '') AS folder_path, f.name, f.mime, f.size,
                       f.status, f.current_version, f.source_module, f.metadata_json::text AS meta_text,
                       f.expires_at, f.deleted_at, f.purge_after, f.created_at
                FROM files f
                LEFT JOIN folders d ON d.id = f.folder_id
                """ + where + " ORDER BY f.created_at DESC, f.id DESC LIMIT ? OFFSET ?");
        for (Object p : params) listSpec = listSpec.param(p);
        listSpec = listSpec.param(safeSize - leadingOnPage).param(Math.max(0L, (long) safePage * safeSize - leadingCount));

        List<PersonalFileDto> items = listSpec.query((rs, rowNum) -> {
            String meta = rs.getString("meta_text");
            JsonNode node = null;
            if (meta != null) {
                try { node = mapper.readTree(meta); } catch (Exception ignored) {}
            }
            return new PersonalFileDto(
                    rs.getLong("id"),
                    rs.getObject("folder_id", Long.class),
                    rs.getString("folder_path"),
                    rs.getString("name"),
                    rs.getString("mime"),
                    rs.getLong("size"),
                    rs.getString("status"),
                    rs.getInt("current_version"),
                    rs.getString("source_module"),
                    node,
                    rs.getObject("expires_at", OffsetDateTime.class),
                    rs.getObject("deleted_at", OffsetDateTime.class),
                    rs.getObject("purge_after", OffsetDateTime.class),
                    rs.getObject("created_at", OffsetDateTime.class)
            );
        }).list();

        return new PersonalFilePage(items, total, totalPages);
    }

    @Transactional
    public UploadSessionResponse createUploadSession(Long userId, CreateUploadRequest req, String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = uploadSessions.findByUserIdAndIdempotencyKey(userId, idempotencyKey.strip());
            if (existing.isPresent()) {
                UploadSession s = existing.get();
                if ("COMPLETED".equals(s.getStatus())) {
                    StoredFile completed = getOwnedCompletedFileOrThrow(userId, s.getCompletedFileId());
                    return new UploadSessionResponse(s.getId(), null, completed.getId(), s.getExpiresAt(), true, toFileDto(completed));
                }
                if ("RESERVED".equals(s.getStatus())) {
                    return new UploadSessionResponse(s.getId(), adapter.presignPutUrl(s.getStagingKey(), 30),
                            s.getActiveFileId(), s.getExpiresAt(), false, null);
                }
                throw new BusinessException(ErrorCode.CONFLICT, "Phiên tải lên trước đó đã bị hủy hoặc hết hạn.");
            }
        }

        if (req.size() <= 0 || req.size() > MAX_SINGLE_FILE_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Dung lượng tệp phải lớn hơn 0 và tối đa 5 GiB.");
        }
        String cleanName = validateCleanName(req.fileName(), "Tên tệp không hợp lệ.");
        validateAllowedExtension(cleanName);

        String retention = "TEMPORARY".equalsIgnoreCase(req.retention()) ? "TEMPORARY" : "PERMANENT";
        String conflictPolicy = "FAIL".equalsIgnoreCase(req.conflictPolicy()) ? "FAIL" : "RENAME";
        String sourceModule = (req.sourceModule() != null && !req.sourceModule().isBlank())
                ? req.sourceModule().strip().toUpperCase(Locale.ROOT) : "LIB";

        if (req.folderId() != null) {
            folders.findByIdAndOwnerIdAndScope(req.folderId(), userId, "PERSONAL")
                    .filter(f -> "READY".equals(f.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục đích."));
        }

        StorageQuota quota = ensureQuotaLocked(userId);
        long remaining = quota.getQuotaBytes() - quota.getUsedBytes() - quota.getReservedBytes();
        if (remaining < req.size()) {
            long needFree = req.size() - Math.max(0L, remaining);
            throw new BusinessException(ErrorCode.CONFLICT,
                    "Không đủ dung lượng kho cá nhân. Cần giải phóng ít nhất " + formatBytes(needFree) + " (" + needFree + " byte). Bạn vẫn có thể tải tệp về máy.");
        }

        String resolvedName = resolveFileName(userId, req.folderId(), cleanName, conflictPolicy, null);

        UUID uploadId = UUID.randomUUID();
        String stagingKey = "staging/personal/" + userId + "/" + uploadId;
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiresAt = now.plusHours(24);

        StoredFile pendingFile = new StoredFile();
        pendingFile.setSection("personal");
        pendingFile.setPrefixPath("");
        pendingFile.setFolderId(req.folderId());
        pendingFile.setName(resolvedName);
        pendingFile.setMime(req.mime() != null && !req.mime().isBlank() ? req.mime().strip() : "application/octet-stream");
        pendingFile.setSize(req.size());
        pendingFile.setMinioKey(stagingKey);
        pendingFile.setInternal(true);
        pendingFile.setReady(false);
        pendingFile.setScope("PERSONAL");
        pendingFile.setOwnerId(userId);
        pendingFile.setStatus("UPLOADING");
        pendingFile.setCurrentVersion(1);
        pendingFile.setSourceModule(sourceModule);
        pendingFile.setCreatedBy(userId);
        pendingFile.setCreatedAt(now);
        pendingFile = files.saveAndFlush(pendingFile);

        UploadSession session = new UploadSession();
        session.setId(uploadId);
        session.setUserId(userId);
        session.setActiveFileId(pendingFile.getId());
        session.setCompletedFileId(null);
        session.setFolderId(req.folderId());
        session.setFileName(resolvedName);
        session.setMime(pendingFile.getMime());
        session.setStagingKey(stagingKey);
        session.setExpectedSize(req.size());
        session.setRetention(retention);
        session.setSourceModule(sourceModule);
        session.setConflictPolicy(conflictPolicy);
        session.setIdempotencyKey(idempotencyKey != null && !idempotencyKey.isBlank() ? idempotencyKey.strip() : null);
        session.setStatus("RESERVED");
        session.setExpiresAt(expiresAt);
        session.setCreatedAt(now);
        uploadSessions.saveAndFlush(session);

        quota.setReservedBytes(quota.getReservedBytes() + req.size());
        quota.setUpdatedAt(now);
        quotas.save(quota);

        cleanupJob.enqueueCleanup(stagingKey, 24);
        cleanupJob.enqueueCleanupOnRollback(stagingKey);
        String url = adapter.presignPutUrl(stagingKey, 30);
        return new UploadSessionResponse(uploadId, url, pendingFile.getId(), expiresAt, false, null);
    }

    @Transactional
    public PersonalFileDto completeUpload(Long userId, UUID uploadId) {
        UploadSession session = uploadSessions.findLockedByIdAndUserId(uploadId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy phiên tải lên."));

        if ("COMPLETED".equals(session.getStatus())) {
            StoredFile completed = getOwnedCompletedFileOrThrow(userId, session.getCompletedFileId());
            return toFileDto(completed);
        }
        if (!"RESERVED".equals(session.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Phiên tải lên đã bị hủy hoặc hết hạn.");
        }
        if (session.getExpiresAt().isBefore(OffsetDateTime.now())) {
            expireSingleSession(session);
            throw new BusinessException(ErrorCode.CONFLICT, "Phiên tải lên đã hết hạn 24 giờ.");
        }

        StorageQuota quota = ensureQuotaLocked(userId);
        StoredFile file = files.findLockedById(session.getActiveFileId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp đang tải."));

        String finalKey = "users/" + userId + "/objects/" + UUID.randomUUID();
        adapter.verifyAndCopy(session.getStagingKey(), finalKey, session.getExpectedSize());
        cleanupJob.enqueueCleanupOnRollback(finalKey);

        try {
            String resolvedName = resolveFileName(userId, file.getFolderId(), file.getName(), session.getConflictPolicy(), file.getId());
            OffsetDateTime now = OffsetDateTime.now();
            boolean isTemp = "TEMPORARY".equals(session.getRetention());

            file.setName(resolvedName);
            file.setMinioKey(finalKey);
            file.setStatus(isTemp ? "TEMPORARY" : "READY");
            file.setReady(!isTemp);
            file.setCurrentVersion(1);
            file.setExpiresAt(isTemp ? now.plusDays(7) : null);
            files.saveAndFlush(file);

            FileVersion v1 = new FileVersion();
            v1.setFileId(file.getId());
            v1.setVersionNo(1);
            v1.setMinioKey(finalKey);
            v1.setSize(file.getSize());
            v1.setCreatedBy(userId);
            v1.setCreatedAt(now);
            versions.saveAndFlush(v1);

            session.setStatus("COMPLETED");
            session.setActiveFileId(null);
            session.setCompletedFileId(file.getId());
            uploadSessions.saveAndFlush(session);

            quota.setReservedBytes(Math.max(0L, quota.getReservedBytes() - session.getExpectedSize()));
            quota.setUsedBytes(quota.getUsedBytes() + file.getSize());
            quota.setUpdatedAt(now);
            quotas.save(quota);

            cleanupJob.enqueueCleanup(session.getStagingKey(), 0);
            recordEvent(file.getId(), userId, isTemp ? "UPLOAD_TEMPORARY" : "UPLOAD_READY",
                    Map.of("size", file.getSize(), "sourceModule", session.getSourceModule()));

            return toFileDto(file);
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                cleanupJob.enqueueCleanupInNewTx(finalKey, 0);
            }
            throw ex;
        }
    }

    @Transactional
    public void cancelUpload(Long userId, UUID uploadId) {
        UploadSession session = uploadSessions.findLockedByIdAndUserId(uploadId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy phiên tải lên."));
        if ("COMPLETED".equals(session.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Phiên tải lên đã hoàn tất.");
        }
        if (!"RESERVED".equals(session.getStatus())) {
            return;
        }
        StorageQuota quota = ensureQuotaLocked(userId);
        quota.setReservedBytes(Math.max(0L, quota.getReservedBytes() - session.getExpectedSize()));
        quota.setUpdatedAt(OffsetDateTime.now());
        quotas.save(quota);

        Long activeFileId = session.getActiveFileId();
        session.setStatus("CANCELLED");
        session.setActiveFileId(null);
        uploadSessions.saveAndFlush(session);

        if (activeFileId != null) {
            files.findById(activeFileId).ifPresent(files::delete);
        }
        cleanupJob.enqueueCleanup(session.getStagingKey(), 0);
    }

    @Transactional
    public void cancelUserReservedUploads(Long userId) {
        for (UploadSession s : uploadSessions.findByUserIdAndStatus(userId, "RESERVED")) {
            cancelUpload(userId, s.getId());
        }
    }

    @Scheduled(fixedDelay = 300000)
    @Transactional
    public int expireStaleUploadSessions() {
        List<UploadSession> expired = uploadSessions.findExpiredReserved(OffsetDateTime.now());
        for (UploadSession s : expired) {
            expireSingleSession(s);
        }
        return expired.size();
    }

    private void expireSingleSession(UploadSession s) {
        if (!"RESERVED".equals(s.getStatus())) return;
        StorageQuota quota = ensureQuotaLocked(s.getUserId());
        quota.setReservedBytes(Math.max(0L, quota.getReservedBytes() - s.getExpectedSize()));
        quota.setUpdatedAt(OffsetDateTime.now());
        quotas.save(quota);

        Long activeId = s.getActiveFileId();
        s.setStatus("EXPIRED");
        s.setActiveFileId(null);
        uploadSessions.saveAndFlush(s);
        if (activeId != null) {
            files.findById(activeId).ifPresent(files::delete);
        }
        cleanupJob.enqueueCleanup(s.getStagingKey(), 0);
    }

    public StoredFile getReadablePersonalFile(Long userId, Long fileId) {
        StoredFile f = files.findById(fileId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp."));
        if (!"PERSONAL".equals(f.getScope()) || !userId.equals(f.getOwnerId())
                || (!"READY".equals(f.getStatus()) && !"TEMPORARY".equals(f.getStatus()))) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp.");
        }
        return f;
    }

    @Transactional
    public PersonalFileDto updateFile(Long userId, Long fileId, UpdateFileRequest req) {
        StoredFile file = files.findLockedById(fileId)
                .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp."));
        if (!"READY".equals(file.getStatus()) && !"TEMPORARY".equals(file.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Không thể chỉnh sửa tệp trong thùng rác hoặc đang xóa.");
        }

        Long nextFolderId = req.moveToRoot() ? null : (req.folderId() != null ? req.folderId() : file.getFolderId());
        if (nextFolderId != null) {
            folders.findByIdAndOwnerIdAndScope(nextFolderId, userId, "PERSONAL")
                    .filter(d -> "READY".equals(d.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục đích."));
        }
        String nextName = req.name() != null ? validateCleanName(req.name(), "Tên tệp không hợp lệ.") : file.getName();
        validateAllowedExtension(nextName);
        resolveFileName(userId, nextFolderId, nextName, "FAIL", file.getId());

        file.setFolderId(nextFolderId);
        file.setName(nextName);
        if (Boolean.TRUE.equals(req.keepPermanent()) && "TEMPORARY".equals(file.getStatus())) {
            file.setStatus("READY");
            file.setReady(true);
            file.setExpiresAt(null);
            recordEvent(file.getId(), userId, "KEEP_PERMANENT", Map.of());
        } else {
            recordEvent(file.getId(), userId, "UPDATE_FILE", Map.of("name", nextName));
        }
        files.saveAndFlush(file);
        return toFileDto(file);
    }

    @Transactional
    public Map<String, Integer> moveToTrash(Long userId, TrashMoveRequest req) {
        OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime purgeAfter = now.plusDays(30);
        int movedFiles = 0;
        int movedFolders = 0;

        if (req.folderIds() != null) {
            for (Long fid : req.folderIds()) {
                PersonalFolder root = folders.findLockedByIdAndOwnerId(fid, userId)
                        .filter(d -> "READY".equals(d.getStatus()))
                        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục."));
                List<PersonalFolder> subtree = new ArrayList<>();
                subtree.add(root);
                subtree.addAll(folders.findByOwnerIdAndScopeAndPathStartingWith(userId, "PERSONAL", root.getPath() + "/")
                        .stream().filter(d -> "READY".equals(d.getStatus())).toList());
                List<Long> folderIds = subtree.stream().map(PersonalFolder::getId).toList();

                List<StoredFile> insideFiles = db.sql("""
                        SELECT id FROM files
                        WHERE owner_id = ? AND scope = 'PERSONAL' AND status IN ('READY', 'TEMPORARY')
                          AND folder_id = ANY(?)
                        """).param(userId).param(folderIds.toArray(Long[]::new)).query(Long.class).list()
                        .stream().map(id -> files.findLockedById(id).orElse(null))
                        .filter(f -> f != null).toList();

                for (StoredFile f : insideFiles) {
                    ensureNoOpenWorkflow(f.getId());
                    f.setStatus("TRASH");
                    f.setReady(false);
                    f.setDeletedAt(now);
                    f.setPurgeAfter(purgeAfter);
                    f.setExpiresAt(null);
                    files.save(f);
                    recordEvent(f.getId(), userId, "MOVE_TO_TRASH", Map.of());
                    movedFiles++;
                }
                for (PersonalFolder d : subtree) {
                    d.setStatus("TRASH");
                    d.setDeletedAt(now);
                    d.setPurgeAfter(purgeAfter);
                    folders.save(d);
                    movedFolders++;
                }
            }
        }

        if (req.fileIds() != null) {
            for (Long id : req.fileIds()) {
                StoredFile f = files.findLockedById(id)
                        .filter(x -> "PERSONAL".equals(x.getScope()) && userId.equals(x.getOwnerId()))
                        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp."));
                if (!"READY".equals(f.getStatus()) && !"TEMPORARY".equals(f.getStatus())) {
                    continue;
                }
                ensureNoOpenWorkflow(f.getId());
                f.setStatus("TRASH");
                f.setReady(false);
                f.setDeletedAt(now);
                f.setPurgeAfter(purgeAfter);
                f.setExpiresAt(null);
                files.save(f);
                recordEvent(f.getId(), userId, "MOVE_TO_TRASH", Map.of());
                movedFiles++;
            }
        }
        return Map.of("movedFiles", movedFiles, "movedFolders", movedFolders);
    }

    public TrashListResponse listTrash(Long userId, int page, int size) {
        int pageSize = Math.min(100, Math.max(1, size));
        int pageIndex = Math.max(0, page);
        var folderPage = folders.findByOwnerIdAndScopeAndStatusOrderByPathAscIdAsc(
                userId, "PERSONAL", "TRASH", org.springframework.data.domain.PageRequest.of(pageIndex, pageSize));
        var trashFolders = folderPage.getContent().stream().map(this::toFolderDto).toList();
        // Folders precede files, including the page where the two lists meet.
        var trashFiles = fileWindow(userId, null, "TRASH_AND_PURGING", null, null, pageIndex, pageSize,
                folderPage.getTotalElements(), trashFolders.size());
        long total = folderPage.getTotalElements() + trashFiles.totalElements();
        return new TrashListResponse(trashFolders, trashFiles.items(), total, (int) Math.ceil((double) total / pageSize));
    }

    @Transactional
    public void restoreFromTrash(Long userId, String type, Long id, RestoreRequest req) {
        String policy = (req != null && "FAIL".equalsIgnoreCase(req.conflictPolicy())) ? "FAIL" : "RENAME";
        OffsetDateTime now = OffsetDateTime.now();

        if ("FOLDER".equalsIgnoreCase(type)) {
            PersonalFolder root = folders.findLockedByIdAndOwnerId(id, userId)
                    .filter(d -> "TRASH".equals(d.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục trong thùng rác."));
            if (root.getPurgeAfter() != null && root.getPurgeAfter().isBefore(now)) {
                throw new BusinessException(ErrorCode.CONFLICT, "Thư mục đã quá hạn khôi phục.");
            }
            Long targetParentId = resolveRestoreParentId(userId, root.getParentId(), req);
            String parentPath = targetParentId == null ? "" :
                    folders.findByIdAndOwnerIdAndScope(targetParentId, userId, "PERSONAL").map(PersonalFolder::getPath).orElse("");
            String nextName = resolveFolderName(userId, targetParentId, root.getName(), policy, root.getId());
            String oldPath = root.getPath();
            String newPath = parentPath.isEmpty() ? nextName : parentPath + "/" + nextName;

            OffsetDateTime batchDeletedAt = root.getDeletedAt();
            List<PersonalFolder> subtree = new ArrayList<>();
            subtree.add(root);
            subtree.addAll(folders.findByOwnerIdAndScopeAndPathStartingWith(userId, "PERSONAL", oldPath + "/")
                    .stream()
                    .filter(d -> "TRASH".equals(d.getStatus()))
                    .filter(d -> batchDeletedAt == null || Objects.equals(d.getDeletedAt(), batchDeletedAt))
                    .toList());

            root.setParentId(targetParentId);
            root.setName(nextName);
            for (PersonalFolder d : subtree) {
                d.setPath(d.getId().equals(root.getId()) ? newPath : newPath + d.getPath().substring(oldPath.length()));
                d.setStatus("READY");
                d.setDeletedAt(null);
                d.setPurgeAfter(null);
                d.setUpdatedAt(now);
                folders.save(d);
            }
            List<Long> folderIds = subtree.stream().map(PersonalFolder::getId).toList();
            List<Long> fileIds;
            if (batchDeletedAt != null) {
                fileIds = db.sql("""
                        SELECT id FROM files
                        WHERE owner_id = ? AND scope = 'PERSONAL' AND status = 'TRASH'
                          AND folder_id = ANY(?)
                          AND deleted_at = ?
                          AND (purge_after IS NULL OR purge_after >= ?)
                        """).param(userId).param(folderIds.toArray(Long[]::new)).param(batchDeletedAt).param(now).query(Long.class).list();
            } else {
                fileIds = db.sql("""
                        SELECT id FROM files
                        WHERE owner_id = ? AND scope = 'PERSONAL' AND status = 'TRASH'
                          AND folder_id = ANY(?)
                          AND (purge_after IS NULL OR purge_after >= ?)
                        """).param(userId).param(folderIds.toArray(Long[]::new)).param(now).query(Long.class).list();
            }
            for (Long fid : fileIds) {
                files.findLockedById(fid).ifPresent(f -> {
                    f.setName(resolveFileName(userId, f.getFolderId(), f.getName(), policy, f.getId()));
                    f.setStatus("READY");
                    f.setReady(true);
                    f.setDeletedAt(null);
                    f.setPurgeAfter(null);
                    files.save(f);
                    recordEvent(f.getId(), userId, "RESTORE", Map.of());
                });
            }
            return;
        }

        StoredFile file = files.findLockedById(id)
                .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId()) && "TRASH".equals(f.getStatus()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp trong thùng rác."));
        if (file.getPurgeAfter() != null && file.getPurgeAfter().isBefore(now)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp đã quá hạn khôi phục.");
        }
        Long targetFolderId = resolveRestoreParentId(userId, file.getFolderId(), req);
        String nextName = resolveFileName(userId, targetFolderId, file.getName(), policy, file.getId());
        file.setFolderId(targetFolderId);
        file.setName(nextName);
        file.setStatus("READY");
        file.setReady(true);
        file.setDeletedAt(null);
        file.setPurgeAfter(null);
        files.saveAndFlush(file);
        recordEvent(file.getId(), userId, "RESTORE", Map.of());
    }

    private Long resolveRestoreParentId(Long userId, Long originalParentId, RestoreRequest req) {
        if (req != null && req.toRoot()) {
            return null;
        }
        if (req != null && req.targetFolderId() != null) {
            folders.findByIdAndOwnerIdAndScope(req.targetFolderId(), userId, "PERSONAL")
                    .filter(d -> "READY".equals(d.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Thư mục đích không tồn tại."));
            return req.targetFolderId();
        }
        if (originalParentId == null) {
            return null;
        }
        var parentOpt = folders.findByIdAndOwnerIdAndScope(originalParentId, userId, "PERSONAL")
                .filter(d -> "READY".equals(d.getStatus()));
        if (parentOpt.isPresent()) {
            return originalParentId;
        }
        throw new BusinessException(ErrorCode.CONFLICT, "Thư mục cha ban đầu không còn tồn tại. Vui lòng chọn thư mục đích mới.");
    }

    private record PurgeTarget(Long fileId, String name, long size, Set<String> minioKeys) {}

    public long purgeFilePermanent(Long userId, Long fileId) {
        TransactionTemplate requiresNew = new TransactionTemplate(txManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        PurgeTarget target = requiresNew.execute(status -> {
            StoredFile file = files.findLockedById(fileId)
                    .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp."));
            if (!"TRASH".equals(file.getStatus()) && !"TEMPORARY".equals(file.getStatus()) && !"PURGING".equals(file.getStatus())) {
                throw new BusinessException(ErrorCode.CONFLICT, "Chỉ có thể xóa vĩnh viễn tệp trong thùng rác hoặc tệp tạm.");
            }
            ensureNoOpenWorkflow(file.getId());

            file.setStatus("PURGING");
            file.setReady(false);
            files.saveAndFlush(file);

            Set<String> keys = new LinkedHashSet<>();
            for (FileVersion v : versions.findByFileIdOrderByVersionNoAsc(file.getId())) {
                if (v.getMinioKey() != null && !v.getMinioKey().isBlank()) {
                    keys.add(v.getMinioKey());
                }
            }
            if (file.getMinioKey() != null && !file.getMinioKey().isBlank()) {
                keys.add(file.getMinioKey());
            }
            return new PurgeTarget(file.getId(), file.getName(), file.getSize(), keys);
        });

        if (target == null) {
            return 0L;
        }

        for (String key : target.minioKeys()) {
            adapter.deleteObject(key);
        }

        Long freedResult = requiresNew.execute(status -> {
            StoredFile managed = files.findLockedById(target.fileId())
                    .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId()))
                    .orElse(null);
            if (managed == null || !"PURGING".equals(managed.getStatus())) {
                return 0L;
            }
            long freed = managed.getSize();
            long deletedFileId = managed.getId();
            String deletedName = managed.getName();

            StorageQuota quota = ensureQuotaLocked(userId);
            quota.setUsedBytes(Math.max(0L, quota.getUsedBytes() - freed));
            quota.setUpdatedAt(OffsetDateTime.now());
            quotas.save(quota);

            files.delete(managed);
            files.flush();
            recordEvent(null, userId, "PURGED", Map.of("deletedFileId", deletedFileId, "name", deletedName, "freedBytes", freed));
            return freed;
        });
        return freedResult != null ? freedResult : 0L;
    }

    @Transactional
    public CleanupPreviewResponse previewCleanup(Long userId, String scopeRaw) {
        String targetStatus = "TRASH".equalsIgnoreCase(scopeRaw) ? "TRASH" : "TEMPORARY";
        List<CleanupPreviewItem> items = db.sql("""
                SELECT id, name, current_version, size, status
                FROM files
                WHERE owner_id = ? AND scope = 'PERSONAL' AND status = ?
                ORDER BY id ASC
                """).param(userId).param(targetStatus).query((rs, rowNum) -> new CleanupPreviewItem(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getInt("current_version"),
                rs.getLong("size"),
                rs.getString("status")
        )).list();

        long estimated = items.stream().mapToLong(CleanupPreviewItem::size).sum();
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(10);
        String token = buildCleanupToken(userId, targetStatus, expiresAt.toEpochSecond(), items);
        return new CleanupPreviewResponse(token, expiresAt, items, estimated);
    }

    public CleanupConfirmResponse confirmCleanup(Long userId, String token) {
        String[] parts = parseAndVerifyCleanupToken(userId, token);
        String targetStatus = parts[1];
        long expEpoch = Long.parseLong(parts[2]);
        String expectedSignatureList = parts[3];

        if (OffsetDateTime.now().toEpochSecond() > expEpoch) {
            throw new BusinessException(ErrorCode.CONFLICT, "Phiên xem trước dọn dẹp đã hết hạn. Vui lòng xem trước lại.");
        }

        List<CleanupPreviewItem> currentItems = db.sql("""
                SELECT id, name, current_version, size, status
                FROM files
                WHERE owner_id = ? AND scope = 'PERSONAL' AND status = ?
                ORDER BY id ASC
                """).param(userId).param(targetStatus).query((rs, rowNum) -> new CleanupPreviewItem(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getInt("current_version"),
                rs.getLong("size"),
                rs.getString("status")
        )).list();

        String currentSignatureList = encodeItemVersions(currentItems);
        if (!currentSignatureList.equals(expectedSignatureList)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Phạm vi tệp cần dọn đã thay đổi. Vui lòng xem trước lại trước khi xác nhận.");
        }

        int deleted = 0;
        long actualFreed = 0L;
        List<Long> failed = new ArrayList<>();
        for (CleanupPreviewItem item : currentItems) {
            try {
                long freed = purgeFilePermanent(userId, item.fileId());
                actualFreed += freed;
                deleted++;
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(PersonalStorageService.class)
                        .warn("Không thể xóa tệp #{} khi dọn dẹp: {}", item.fileId(), ex.getMessage(), ex);
                failed.add(item.fileId());
            }
        }
        return new CleanupConfirmResponse(deleted, actualFreed, failed);
    }

    @Scheduled(fixedDelay = 3600000)
    public int autoPurgeExpiredIfEnabled() {
        if (!autoPurgeEnabled) {
            return 0;
        }
        OffsetDateTime now = OffsetDateTime.now();
        List<Object[]> due = db.sql("""
                SELECT id, owner_id FROM files
                WHERE scope = 'PERSONAL'
                  AND ((status = 'TEMPORARY' AND expires_at IS NOT NULL AND expires_at <= ?)
                    OR (status = 'TRASH' AND purge_after IS NOT NULL AND purge_after <= ?))
                LIMIT 100
                """).param(now).param(now).query((rs, rowNum) -> new Object[]{rs.getLong("id"), rs.getLong("owner_id")}).list();
        int count = 0;
        for (Object[] row : due) {
            try {
                purgeFilePermanent((Long) row[1], (Long) row[0]);
                count++;
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(PersonalStorageService.class)
                        .warn("Tự động dọn tệp #{} thất bại: {}", row[0], ex.getMessage());
            }
        }
        return count;
    }

    @Scheduled(fixedDelay = 300000)
    public int retryConfirmedPurgingFiles() {
        List<Object[]> stuck = db.sql("""
                SELECT id, owner_id FROM files
                WHERE scope = 'PERSONAL' AND status = 'PURGING'
                ORDER BY id ASC
                LIMIT 100
                """).query((rs, rowNum) -> new Object[]{rs.getLong("id"), rs.getLong("owner_id")}).list();
        int count = 0;
        for (Object[] row : stuck) {
            try {
                purgeFilePermanent((Long) row[1], (Long) row[0]);
                count++;
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(PersonalStorageService.class)
                        .warn("Thử lại xóa tệp PURGING #{} thất bại: {}", row[0], ex.getMessage());
            }
        }
        return count;
    }

    @Transactional
    public PersonalFileDto saveBytesToPersonal(
            Long userId, Long folderId, String rawName, String mime, byte[] data,
            String retentionRaw, String sourceModule, String conflictPolicy, String idempotencyKey, JsonNode metadataJson
    ) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = uploadSessions.findByUserIdAndIdempotencyKey(userId, idempotencyKey.strip());
            if (existing.isPresent() && "COMPLETED".equals(existing.get().getStatus())) {
                StoredFile completed = getOwnedCompletedFileOrThrow(userId, existing.get().getCompletedFileId());
                return toFileDto(completed);
            }
        }
        if (folderId != null) {
            folders.findByIdAndOwnerIdAndScope(folderId, userId, "PERSONAL")
                    .filter(d -> "READY".equals(d.getStatus()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy thư mục đích."));
        }
        String cleanName = validateCleanName(rawName, "Tên tệp không hợp lệ.");
        if (!"DOC_DRAFT".equals(sourceModule)) {
            validateAllowedExtension(cleanName);
        }

        StorageQuota quota = ensureQuotaLocked(userId);
        long remaining = quota.getQuotaBytes() - quota.getUsedBytes() - quota.getReservedBytes();
        if (remaining < data.length) {
            long needFree = data.length - Math.max(0L, remaining);
            throw new BusinessException(ErrorCode.CONFLICT,
                    "Không đủ dung lượng kho cá nhân. Cần giải phóng ít nhất " + formatBytes(needFree) + " (" + needFree + " byte).");
        }

        String policy = "FAIL".equalsIgnoreCase(conflictPolicy) ? "FAIL" : "RENAME";
        String resolvedName = resolveFileName(userId, folderId, cleanName, policy, null);
        boolean isTemp = "TEMPORARY".equalsIgnoreCase(retentionRaw);
        OffsetDateTime now = OffsetDateTime.now();
        String key = "users/" + userId + "/objects/" + UUID.randomUUID();

        adapter.putBytes(key, data, mime, "Không thể lưu tệp vào kho cá nhân.");
        cleanupJob.enqueueCleanupOnRollback(key);
        try {
            StoredFile file = new StoredFile();
            file.setSection("personal");
            file.setPrefixPath("");
            file.setFolderId(folderId);
            file.setName(resolvedName);
            file.setMime(mime != null && !mime.isBlank() ? mime : "application/octet-stream");
            file.setSize(data.length);
            file.setMinioKey(key);
            file.setInternal(true);
            file.setReady(!isTemp);
            file.setScope("PERSONAL");
            file.setOwnerId(userId);
            file.setStatus(isTemp ? "TEMPORARY" : "READY");
            file.setCurrentVersion(1);
            file.setSourceModule(sourceModule);
            file.setMetadataJson(metadataJson);
            file.setExpiresAt(isTemp ? now.plusDays(7) : null);
            file.setCreatedBy(userId);
            file.setCreatedAt(now);
            file = files.saveAndFlush(file);

            FileVersion v1 = new FileVersion();
            v1.setFileId(file.getId());
            v1.setVersionNo(1);
            v1.setMinioKey(key);
            v1.setSize(data.length);
            v1.setCreatedBy(userId);
            v1.setCreatedAt(now);
            versions.saveAndFlush(v1);

            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                UploadSession s = new UploadSession();
                s.setId(UUID.randomUUID());
                s.setUserId(userId);
                s.setActiveFileId(null);
                s.setCompletedFileId(file.getId());
                s.setFolderId(folderId);
                s.setFileName(resolvedName);
                s.setMime(file.getMime());
                s.setStagingKey(key);
                s.setExpectedSize(data.length);
                s.setRetention(isTemp ? "TEMPORARY" : "PERMANENT");
                s.setSourceModule(sourceModule);
                s.setConflictPolicy(policy);
                s.setIdempotencyKey(idempotencyKey.strip());
                s.setStatus("COMPLETED");
                s.setExpiresAt(now.plusHours(24));
                s.setCreatedAt(now);
                uploadSessions.saveAndFlush(s);
            }

            quota.setUsedBytes(quota.getUsedBytes() + data.length);
            quota.setUpdatedAt(now);
            quotas.save(quota);

            recordEvent(file.getId(), userId, "SAVE_FROM_" + sourceModule, Map.of("size", data.length));
            return toFileDto(file);
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                cleanupJob.enqueueCleanupInNewTx(key, 0);
            }
            throw ex;
        }
    }

    @Transactional
    public PersonalFileDto saveOrUpdateDocDraft(Long userId, DocDraftRequest req) {
        byte[] bytes;
        try {
            bytes = mapper.writeValueAsBytes(req.payload());
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Dữ liệu bản nháp không hợp lệ.");
        }
        String title = validateCleanName(req.title() != null ? req.title() : "Ban nhap", "Tên bản nháp không hợp lệ.");
        String fileName = title.toLowerCase(Locale.ROOT).endsWith(".draft.json") ? title : title + ".draft.json";

        if (req.id() != null) {
            StoredFile existing = files.findLockedById(req.id())
                    .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId())
                            && "READY".equals(f.getStatus()) && "DOC_DRAFT".equals(f.getSourceModule()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy bản nháp."));
            StorageQuota quota = ensureQuotaLocked(userId);
            long delta = bytes.length - existing.getSize();
            if (delta > 0 && (quota.getQuotaBytes() - quota.getUsedBytes() - quota.getReservedBytes()) < delta) {
                throw new BusinessException(ErrorCode.CONFLICT, "Không đủ dung lượng để cập nhật bản nháp.");
            }
            String nextKey = "users/" + userId + "/objects/" + UUID.randomUUID();
            adapter.putBytes(nextKey, bytes, "application/json", "Không lưu được bản nháp.");
            cleanupJob.enqueueCleanupOnRollback(nextKey);
            String oldKey = existing.getMinioKey();
            int nextVer = existing.getCurrentVersion() + 1;
            existing.setName(resolveFileName(userId, existing.getFolderId(), fileName, "RENAME", existing.getId()));
            existing.setSize(bytes.length);
            existing.setMinioKey(nextKey);
            existing.setCurrentVersion(nextVer);
            existing.setMetadataJson(req.payload());
            files.saveAndFlush(existing);

            FileVersion ver = new FileVersion();
            ver.setFileId(existing.getId());
            ver.setVersionNo(nextVer);
            ver.setMinioKey(nextKey);
            ver.setSize(bytes.length);
            ver.setCreatedBy(userId);
            versions.saveAndFlush(ver);

            quota.setUsedBytes(Math.max(0L, quota.getUsedBytes() + delta));
            quota.setUpdatedAt(OffsetDateTime.now());
            quotas.save(quota);
            cleanupJob.enqueueCleanup(oldKey, 0);
            recordEvent(existing.getId(), userId, "UPDATE_DOC_DRAFT", Map.of("version", nextVer));
            return toFileDto(existing);
        }

        return saveBytesToPersonal(userId, req.folderId(), fileName, "application/json", bytes,
                "PERMANENT", "DOC_DRAFT", "RENAME", null, req.payload());
    }

    public JsonNode getDocDraftPayload(Long userId, Long draftId) {
        StoredFile f = getReadablePersonalFile(userId, draftId);
        if (!"DOC_DRAFT".equals(f.getSourceModule())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy bản nháp.");
        }
        try (var stream = adapter.open(f.getMinioKey())) {
            return mapper.readTree(stream.readAllBytes());
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            if (f.getMetadataJson() != null) return f.getMetadataJson();
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không đọc được dữ liệu bản nháp.");
        }
    }

    public void recordEvent(Long fileId, Long actorId, String type, Map<String, Object> detail) {
        StorageEvent ev = new StorageEvent();
        ev.setFileId(fileId);
        ev.setActorId(actorId);
        ev.setEventType(type);
        ev.setDetailJson(mapper.valueToTree(detail != null ? detail : Map.of()));
        events.save(ev);
    }

    private void ensureNoOpenWorkflow(Long fileId) {
        Boolean hasPendingPub = db.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'publication_requests'
                ) AND EXISTS(
                    SELECT 1 FROM publication_requests WHERE source_file_id = ? AND status = 'PENDING'
                )
                """).param(fileId).query(Boolean.class).optional().orElse(false);
        if (Boolean.TRUE.equals(hasPendingPub)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp đang có yêu cầu công bố chờ duyệt. Hãy rút đề xuất trước khi xóa.");
        }
        Boolean hasPendingTransfer = db.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'transfer_items'
                ) AND EXISTS(
                    SELECT 1 FROM transfer_items WHERE file_id = ? AND status IN ('PENDING', 'IN_PROGRESS')
                )
                """).param(fileId).query(Boolean.class).optional().orElse(false);
        if (Boolean.TRUE.equals(hasPendingTransfer)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp đang nằm trong phiên bàn giao chưa hoàn tất.");
        }
    }

    public String resolveFileName(Long ownerId, Long folderId, String cleanName, String conflictPolicy, Long excludeFileId) {
        String candidate = cleanName;
        int idx = 1;
        while (hasActiveFileConflict(ownerId, folderId, candidate, excludeFileId)) {
            if ("FAIL".equalsIgnoreCase(conflictPolicy)) {
                throw new BusinessException(ErrorCode.CONFLICT, "Đã có tệp trùng tên trong thư mục đích: " + candidate);
            }
            int dot = cleanName.lastIndexOf('.');
            candidate = dot > 0
                    ? cleanName.substring(0, dot) + " (" + idx + ")" + cleanName.substring(dot)
                    : cleanName + " (" + idx + ")";
            idx++;
        }
        return candidate;
    }

    private boolean hasActiveFileConflict(Long ownerId, Long folderId, String name, Long excludeFileId) {
        return Boolean.TRUE.equals(db.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM files
                    WHERE owner_id = ? AND scope = 'PERSONAL' AND status IN ('READY', 'TEMPORARY')
                      AND COALESCE(folder_id, 0) = ?
                      AND LOWER(name) = LOWER(?)
                      AND id <> ?
                )
                """).param(ownerId)
                .param(folderId != null ? folderId : 0L)
                .param(name)
                .param(excludeFileId != null ? excludeFileId : -1L)
                .query(Boolean.class).single());
    }

    private String resolveFolderName(Long ownerId, Long parentId, String cleanName, String policy, Long excludeId) {
        String candidate = cleanName;
        int idx = 1;
        while (true) {
            var existing = folders.findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(
                    ownerId, "PERSONAL", "READY", parentId, candidate);
            if (existing.isEmpty() || existing.get().getId().equals(excludeId)) {
                return candidate;
            }
            if ("FAIL".equalsIgnoreCase(policy)) {
                throw new BusinessException(ErrorCode.CONFLICT, "Đã có thư mục trùng tên tại đích: " + candidate);
            }
            candidate = cleanName + " (" + idx + ")";
            idx++;
        }
    }

    public static String validateCleanName(String raw, String errMsg) {
        if (raw == null) throw new BusinessException(ErrorCode.INVALID_INPUT, errMsg);
        String name = raw.strip();
        if (name.isEmpty() || name.length() > 255 || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, errMsg);
        }
        return name;
    }

    private static void validateAllowedExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && dot < fileName.length() - 1) {
            String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (BLOCKED_EXTENSIONS.contains(ext)) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Định dạng tệp ." + ext + " không được phép lưu trữ.");
            }
        }
    }

    private FolderDto toFolderDto(PersonalFolder f) {
        return new FolderDto(f.getId(), f.getParentId(), f.getName(), f.getPath(), f.getStatus(),
                f.getUpdatedAt(), f.getDeletedAt(), f.getPurgeAfter());
    }

    private StoredFile getOwnedCompletedFileOrThrow(Long userId, Long completedFileId) {
        if (completedFileId == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Tệp không còn tồn tại.");
        }
        return files.findById(completedFileId)
                .filter(f -> "PERSONAL".equals(f.getScope())
                        && userId.equals(f.getOwnerId())
                        && ("READY".equals(f.getStatus()) || "TEMPORARY".equals(f.getStatus())))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Tệp không còn tồn tại."));
    }

    public PersonalFileDto toFileDto(StoredFile f) {
        String folderPath = f.getFolderId() == null ? "" :
                folders.findById(f.getFolderId())
                        .filter(d -> f.getOwnerId() == null || f.getOwnerId().equals(d.getOwnerId()))
                        .map(PersonalFolder::getPath)
                        .orElse("");
        return new PersonalFileDto(
                f.getId(), f.getFolderId(), folderPath, f.getName(), f.getMime(), f.getSize(),
                f.getStatus(), f.getCurrentVersion(), f.getSourceModule(), f.getMetadataJson(),
                f.getExpiresAt(), f.getDeletedAt(), f.getPurgeAfter(), f.getCreatedAt()
        );
    }

    private String buildCleanupToken(Long userId, String scope, long expEpoch, List<CleanupPreviewItem> items) {
        String sigList = encodeItemVersions(items);
        String payload = userId + "|" + scope + "|" + expEpoch + "|" + sigList;
        String digest = sha256Hex(payload + "|accoffice-cleanup-v1");
        String full = payload + "|" + digest;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(full.getBytes(StandardCharsets.UTF_8));
    }

    private String[] parseAndVerifyCleanupToken(Long userId, String token) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|", 5);
            if (parts.length != 5) throw new IllegalArgumentException();
            long tokenUserId = Long.parseLong(parts[0]);
            if (tokenUserId != userId) throw new IllegalArgumentException();
            String payload = parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + parts[3];
            String expectedDigest = sha256Hex(payload + "|accoffice-cleanup-v1");
            if (!expectedDigest.equals(parts[4])) throw new IllegalArgumentException();
            return parts;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Mã xác nhận dọn dẹp không hợp lệ.");
        }
    }

    private String encodeItemVersions(List<CleanupPreviewItem> items) {
        return items.stream()
                .sorted(Comparator.comparingLong(CleanupPreviewItem::fileId))
                .map(i -> i.fileId() + ":" + i.version())
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    }

    private static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.1f KiB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MiB", mb);
        return String.format(Locale.ROOT, "%.2f GiB", mb / 1024.0);
    }
}
