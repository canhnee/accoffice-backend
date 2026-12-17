package com.accoffice.storage;

import com.accoffice.auth.model.User;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.JwtTokenProvider;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.storage.model.FileVersion;
import com.accoffice.storage.model.PersonalFolder;
import com.accoffice.storage.model.StorageQuota;
import com.accoffice.storage.model.TransferItem;
import com.accoffice.storage.model.TransferRequest;
import com.accoffice.storage.repository.FileVersionRepository;
import com.accoffice.storage.repository.PersonalFolderRepository;
import com.accoffice.storage.repository.StorageQuotaRepository;
import com.accoffice.storage.repository.TransferItemRepository;
import com.accoffice.storage.repository.TransferRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TransferService {

    public static final String HANDOVER_ROOT_NAME = "Được bàn giao";

    public record TransferPreviewReq(Long fromUserId, Long toUserId, List<Long> fileIds, String reason) {}
    public record TransferPreviewItem(Long fileId, int version, String fileName, long size, String relativePath, boolean hasConflict) {}
    public record TransferPreviewRes(
            String previewToken, OffsetDateTime expiresAt,
            Long fromUserId, Long toUserId,
            List<TransferPreviewItem> items, long totalBytes,
            long receiverQuotaBytes, long receiverUsedBytes, long receiverReservedBytes, long receiverRemainingBytes,
            boolean quotaSufficient
    ) {}
    public record TransferConfirmReq(String previewToken, Long transferId, boolean retryFailedOnly, String reason) {}
    public record TransferConfirmRes(Long transferId, String status, List<TransferItem> items) {}

    private final UserRepository users;
    private final StoredFileRepository files;
    private final PersonalFolderRepository folders;
    private final FileVersionRepository versions;
    private final StorageQuotaRepository quotas;
    private final TransferRequestRepository transfers;
    private final TransferItemRepository transferItems;
    private final MinioStorageAdapter adapter;
    private final PersonalStorageService personal;
    private final StorageCleanupJob cleanupJob;
    private final JwtTokenProvider tokens;
    private final JdbcClient db;
    private final ApplicationEventPublisher activityEvents;
    private final PlatformTransactionManager txManager;

    public List<TransferRequest> listTransfers() {
        return transfers.findTop50ByOrderByCreatedAtDescIdDesc();
    }

    public List<TransferItem> listItems(Long transferId) {
        return transferItems.findByTransferIdOrderByIdAsc(transferId);
    }

    @Transactional
    public TransferPreviewRes preview(TransferPreviewReq req) {
        if (req.fromUserId() == null || req.toUserId() == null || req.fromUserId().equals(req.toUserId())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn tài khoản nguồn và tài khoản nhận khác nhau.");
        }
        users.findById(req.fromUserId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tài khoản nguồn."));
        User receiver = users.findById(req.toUserId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tài khoản nhận."));
        if (!receiver.isActive()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tài khoản nhận phải đang hoạt động.");
        }

        // Only eligible READY PERSONAL files (exclude TEMPORARY, TRASH, UPLOADING, PURGING, AI_CHAT)
        List<StoredFile> eligible = findEligibleFiles(req.fromUserId(), req.fileIds());
        StorageQuota receiverQuota = personal.ensureQuotaLocked(req.toUserId());
        long remaining = Math.max(0L, receiverQuota.getQuotaBytes() - receiverQuota.getUsedBytes() - receiverQuota.getReservedBytes());

        List<TransferPreviewItem> previewItems = new ArrayList<>();
        long totalBytes = 0;
        for (StoredFile f : eligible) {
            String relPath = f.getFolderId() == null ? "" :
                    folders.findById(f.getFolderId()).map(PersonalFolder::getPath).orElse("");
            previewItems.add(new TransferPreviewItem(f.getId(), f.getCurrentVersion(), f.getName(), f.getSize(), relPath, false));
            totalBytes += f.getSize();
        }

        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(10);
        String token = buildPreviewToken(req.fromUserId(), req.toUserId(), expiresAt.toEpochSecond(), previewItems);
        return new TransferPreviewRes(
                token, expiresAt, req.fromUserId(), req.toUserId(), previewItems, totalBytes,
                receiverQuota.getQuotaBytes(), receiverQuota.getUsedBytes(), receiverQuota.getReservedBytes(),
                remaining, remaining >= totalBytes
        );
    }

    public TransferConfirmRes confirm(Long adminId, TransferConfirmReq req, String ip) {
        if (req.retryFailedOnly() && req.transferId() != null) {
            return retryFailedItems(adminId, req.transferId(), ip);
        }

        TransactionTemplate requiresNew = new TransactionTemplate(txManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransferRequest tr = requiresNew.execute(status -> prepareTransfer(adminId, req));
        List<TransferItem> createdItems = transferItems.findByTransferIdOrderByIdAsc(tr.getId());
        executeItems(tr, createdItems, adminId, ip);
        return new TransferConfirmRes(tr.getId(), tr.getStatus(), transferItems.findByTransferIdOrderByIdAsc(tr.getId()));
    }

    private TransferRequest prepareTransfer(Long adminId, TransferConfirmReq req) {
        String[] parts = parseAndVerifyPreviewToken(req.previewToken());
        long fromUserId = Long.parseLong(parts[0]);
        long toUserId = Long.parseLong(parts[1]);
        long expEpoch = Long.parseLong(parts[2]);
        String expectedList = parts[3];

        if (OffsetDateTime.now().toEpochSecond() > expEpoch) {
            throw new BusinessException(ErrorCode.CONFLICT, "Bản xem trước bàn giao đã hết hạn. Vui lòng xem trước lại.");
        }

        User receiver = users.findById(toUserId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tài khoản nhận."));
        if (!receiver.isActive()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tài khoản nhận đã bị khóa.");
        }

        List<Long> expectedIds = parseFileIds(expectedList);
        List<StoredFile> currentEligible = findEligibleFiles(fromUserId, expectedIds);
        String currentSig = encodeFileVersions(currentEligible.stream()
                .map(f -> new TransferPreviewItem(f.getId(), f.getCurrentVersion(), f.getName(), f.getSize(), "", false))
                .toList());
        if (!currentSig.equals(expectedList)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Danh sách hoặc phiên bản tệp bàn giao đã thay đổi. Vui lòng xem trước lại.");
        }

        tokens.revokeAll(fromUserId);
        personal.cancelUserReservedUploads(fromUserId);

        List<Long> lockOrder = List.of(Math.min(fromUserId, toUserId), Math.max(fromUserId, toUserId));
        personal.ensureQuotaLocked(lockOrder.get(0));
        personal.ensureQuotaLocked(lockOrder.get(1));
        List<StorageQuota> lockedQuotas = quotas.findLockedByUserIdsOrderByUserIdAsc(lockOrder);
        StorageQuota toQuota = lockedQuotas.stream().filter(q -> q.getUserId().equals(toUserId)).findFirst().orElseThrow();

        long totalBytes = currentEligible.stream().mapToLong(StoredFile::getSize).sum();
        long receiverRemaining = Math.max(0L, toQuota.getQuotaBytes() - toQuota.getUsedBytes() - toQuota.getReservedBytes());
        if (receiverRemaining < totalBytes) {
            throw new BusinessException(ErrorCode.CONFLICT,
                    "Tài khoản nhận không đủ dung lượng (" + totalBytes + " byte cần thiết, còn " + receiverRemaining + " byte). Tệp nguồn vẫn được giữ nguyên.");
        }

        TransferRequest tr = new TransferRequest();
        tr.setFromUserId(fromUserId);
        tr.setToUserId(toUserId);
        tr.setInitiatedBy(adminId);
        tr.setStatus("IN_PROGRESS");
        tr.setReason(req.reason() != null ? req.reason().strip() : "");
        tr = transfers.saveAndFlush(tr);

        for (StoredFile f : currentEligible) {
            String relPath = f.getFolderId() == null ? "" :
                    folders.findById(f.getFolderId()).map(PersonalFolder::getPath).orElse("");
            TransferItem item = new TransferItem();
            item.setTransferId(tr.getId());
            item.setFileId(f.getId());
            item.setSourceVersion(f.getCurrentVersion());
            item.setFileName(f.getName());
            item.setFileSize(f.getSize());
            item.setRelativePath(relPath);
            item.setStatus("PENDING");
            transferItems.saveAndFlush(item);
        }
        return tr;
    }

    private TransferConfirmRes retryFailedItems(Long adminId, Long transferId, String ip) {
        TransferRequest tr = transfers.findById(transferId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy phiên bàn giao."));
        List<TransferItem> failed = transferItems.findByTransferIdOrderByIdAsc(transferId).stream()
                .filter(i -> "FAILED".equals(i.getStatus()))
                .toList();
        executeItems(tr, failed, adminId, ip);
        return new TransferConfirmRes(tr.getId(), tr.getStatus(), transferItems.findByTransferIdOrderByIdAsc(tr.getId()));
    }

    private void executeItems(TransferRequest tr, List<TransferItem> items, Long adminId, String ip) {
        TransactionTemplate requiresNew = new TransactionTemplate(txManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        int succeeded = 0;
        int failed = 0;

        for (TransferItem item : items) {
            if ("TRANSFERRED".equals(item.getStatus())) {
                succeeded++;
                continue;
            }
            try {
                requiresNew.executeWithoutResult(status -> transferSingleItem(tr, item.getId(), adminId));
                succeeded++;
            } catch (RuntimeException ex) {
                requiresNew.executeWithoutResult(status -> {
                    TransferItem ti = transferItems.findById(item.getId()).orElse(null);
                    if (ti != null) {
                        ti.setStatus("FAILED");
                        ti.setErrorMessage(ex.getMessage());
                        ti.setUpdatedAt(OffsetDateTime.now());
                        transferItems.saveAndFlush(ti);
                    }
                });
                failed++;
            }
        }

        final int finalSucceeded = succeeded;
        final int finalFailed = failed;
        requiresNew.executeWithoutResult(status -> {
            TransferRequest managed = transfers.findById(tr.getId()).orElseThrow();
            List<TransferItem> all = transferItems.findByTransferIdOrderByIdAsc(tr.getId());
            boolean anyFailed = all.stream().anyMatch(i -> "FAILED".equals(i.getStatus()));
            boolean anySucceeded = all.stream().anyMatch(i -> "TRANSFERRED".equals(i.getStatus()));
            if (!anyFailed) {
                managed.setStatus("COMPLETED");
                managed.setCompletedAt(OffsetDateTime.now());
            } else if (anySucceeded) {
                managed.setStatus("PARTIAL_FAILED");
            } else {
                managed.setStatus("FAILED");
            }
            transfers.saveAndFlush(managed);
            tr.setStatus(managed.getStatus());
            tr.setCompletedAt(managed.getCompletedAt());
        });

        activityEvents.publishEvent(new ActivityEvent(adminId, "Bàn giao tài liệu",
                "#" + tr.getId() + " (" + tr.getFromUserId() + " → " + tr.getToUserId() + "): "
                        + finalSucceeded + " thành công, " + finalFailed + " lỗi", ip));
    }

    private void transferSingleItem(TransferRequest tr, Long itemId, Long adminId) {
        TransferItem item = transferItems.findById(itemId).orElseThrow();
        List<Long> lockOrder = List.of(Math.min(tr.getFromUserId(), tr.getToUserId()), Math.max(tr.getFromUserId(), tr.getToUserId()));
        personal.ensureQuotaLocked(lockOrder.get(0));
        personal.ensureQuotaLocked(lockOrder.get(1));
        List<StorageQuota> lockedQuotas = quotas.findLockedByUserIdsOrderByUserIdAsc(lockOrder);
        StorageQuota fromQuota = lockedQuotas.stream().filter(q -> q.getUserId().equals(tr.getFromUserId())).findFirst().orElseThrow();
        StorageQuota toQuota = lockedQuotas.stream().filter(q -> q.getUserId().equals(tr.getToUserId())).findFirst().orElseThrow();

        StoredFile file = files.findLockedById(item.getFileId())
                .filter(f -> "PERSONAL".equals(f.getScope())
                        && tr.getFromUserId().equals(f.getOwnerId())
                        && "READY".equals(f.getStatus()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "Tệp nguồn không còn khả dụng để bàn giao."));

        long receiverRemaining = Math.max(0L, toQuota.getQuotaBytes() - toQuota.getUsedBytes() - toQuota.getReservedBytes());
        if (receiverRemaining < file.getSize()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tài khoản nhận không đủ dung lượng cho tệp " + file.getName());
        }

        db.sql("""
                UPDATE publication_requests
                SET status = 'CANCELLED', decision_reason = 'Hủy tự động do bàn giao tài liệu', reviewed_by = ?, reviewed_at = now()
                WHERE source_file_id = ? AND status = 'PENDING'
                """).param(adminId).param(file.getId()).update();

        PersonalFolder handoverRoot = ensureHandoverFolder(tr.getToUserId(), "");
        Long destFolderId = item.getRelativePath() == null || item.getRelativePath().isBlank()
                ? handoverRoot.getId()
                : ensureHandoverFolder(tr.getToUserId(), item.getRelativePath()).getId();

        String oldKey = file.getMinioKey();
        String newKey = "users/" + tr.getToUserId() + "/objects/" + UUID.randomUUID();
        adapter.copyObject(oldKey, newKey);
        cleanupJob.enqueueCleanupOnRollback(newKey);

        try {
            String resolvedName = personal.resolveFileName(tr.getToUserId(), destFolderId, file.getName(), "RENAME", file.getId());
            file.setOwnerId(tr.getToUserId());
            file.setFolderId(destFolderId);
            file.setName(resolvedName);
            file.setMinioKey(newKey);
            files.saveAndFlush(file);

            FileVersion ver = versions.findByFileIdAndVersionNo(file.getId(), file.getCurrentVersion()).orElse(null);
            if (ver != null) {
                ver.setMinioKey(newKey);
                versions.save(ver);
            }

            fromQuota.setUsedBytes(Math.max(0L, fromQuota.getUsedBytes() - file.getSize()));
            toQuota.setUsedBytes(toQuota.getUsedBytes() + file.getSize());
            quotas.save(fromQuota);
            quotas.save(toQuota);

            cleanupJob.enqueueCleanup(oldKey, 0);

            item.setStatus("TRANSFERRED");
            item.setErrorMessage(null);
            item.setUpdatedAt(OffsetDateTime.now());
            transferItems.saveAndFlush(item);

            personal.recordEvent(file.getId(), adminId, "TRANSFERRED", Map.of(
                    "transferId", tr.getId(),
                    "fromUserId", tr.getFromUserId(),
                    "toUserId", tr.getToUserId(),
                    "reason", tr.getReason()
            ));
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                cleanupJob.enqueueCleanupInNewTx(newKey, 0);
            }
            throw ex;
        }
    }

    private PersonalFolder ensureHandoverFolder(Long ownerId, String relativePath) {
        PersonalFolder root = folders.findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(
                ownerId, "PERSONAL", "READY", null, HANDOVER_ROOT_NAME)
                .orElseGet(() -> {
                    PersonalFolder f = new PersonalFolder();
                    f.setOwnerId(ownerId);
                    f.setScope("PERSONAL");
                    f.setParentId(null);
                    f.setName(HANDOVER_ROOT_NAME);
                    f.setPath(HANDOVER_ROOT_NAME);
                    f.setStatus("READY");
                    return folders.saveAndFlush(f);
                });
        if (relativePath == null || relativePath.isBlank()) {
            return root;
        }
        PersonalFolder cur = root;
        for (String seg : relativePath.split("/")) {
            if (seg.isBlank()) continue;
            final Long parentId = cur.getId();
            final String parentPath = cur.getPath();
            cur = folders.findByOwnerIdAndScopeAndStatusAndParentIdAndNameIgnoreCase(
                    ownerId, "PERSONAL", "READY", parentId, seg)
                    .orElseGet(() -> {
                        PersonalFolder sub = new PersonalFolder();
                        sub.setOwnerId(ownerId);
                        sub.setScope("PERSONAL");
                        sub.setParentId(parentId);
                        sub.setName(seg);
                        sub.setPath(parentPath + "/" + seg);
                        sub.setStatus("READY");
                        return folders.saveAndFlush(sub);
                    });
        }
        return cur;
    }

    private List<StoredFile> findEligibleFiles(Long ownerId, List<Long> requestedIds) {
        List<Long> ids;
        if (requestedIds == null || requestedIds.isEmpty()) {
            ids = db.sql("""
                    SELECT id FROM files
                    WHERE owner_id = ? AND scope = 'PERSONAL' AND status = 'READY'
                      AND COALESCE(source_module, 'LIB') <> 'AI_CHAT'
                    ORDER BY id ASC
                    """).param(ownerId).query(Long.class).list();
        } else {
            ids = db.sql("""
                    SELECT id FROM files
                    WHERE owner_id = ? AND scope = 'PERSONAL' AND status = 'READY'
                      AND COALESCE(source_module, 'LIB') <> 'AI_CHAT'
                      AND id = ANY(?)
                    ORDER BY id ASC
                    """).param(ownerId).param(requestedIds.toArray(Long[]::new)).query(Long.class).list();
        }
        List<StoredFile> result = new ArrayList<>();
        for (Long id : ids) {
            files.findById(id).ifPresent(result::add);
        }
        return result;
    }

    private String buildPreviewToken(Long fromId, Long toId, long expEpoch, List<TransferPreviewItem> items) {
        String sigList = encodeFileVersions(items);
        String payload = fromId + "|" + toId + "|" + expEpoch + "|" + sigList;
        String digest = sha256Hex(payload + "|accoffice-transfer-v1");
        return Base64.getUrlEncoder().withoutPadding().encodeToString((payload + "|" + digest).getBytes(StandardCharsets.UTF_8));
    }

    private String[] parseAndVerifyPreviewToken(String token) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|", 5);
            if (parts.length != 5) throw new IllegalArgumentException();
            String payload = parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + parts[3];
            if (!sha256Hex(payload + "|accoffice-transfer-v1").equals(parts[4])) throw new IllegalArgumentException();
            return parts;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Mã xác nhận bàn giao không hợp lệ.");
        }
    }

    private String encodeFileVersions(List<TransferPreviewItem> items) {
        return items.stream()
                .sorted(Comparator.comparingLong(TransferPreviewItem::fileId))
                .map(i -> i.fileId() + ":" + i.version())
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    }

    private List<Long> parseFileIds(String sigList) {
        if (sigList == null || sigList.isBlank()) return List.of();
        List<Long> ids = new ArrayList<>();
        for (String pair : sigList.split(",")) {
            if (!pair.isBlank()) {
                ids.add(Long.parseLong(pair.split(":")[0]));
            }
        }
        return ids;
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
}
