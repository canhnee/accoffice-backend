package com.accoffice.storage;

import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import com.accoffice.library.service.BankDirectory;
import com.accoffice.storage.model.FileVersion;
import com.accoffice.storage.model.PublicationRequest;
import com.accoffice.storage.repository.FileVersionRepository;
import com.accoffice.storage.repository.PublicationRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PublicationService {

    public record SubmitPublicationRequest(Long fileId, String targetSection, String targetPrefix, boolean targetInternal, String reason) {}
    public record DecisionRequest(boolean approve, String reason) {}

    private final PublicationRequestRepository publications;
    private final StoredFileRepository files;
    private final FileVersionRepository versions;
    private final UserRepository users;
    private final BankDirectory banks;
    private final MinioStorageAdapter adapter;
    private final PersonalStorageService personal;
    private final StorageCleanupJob cleanupJob;
    private final ApplicationEventPublisher activityEvents;

    public List<PublicationRequest> listMine(Long userId) {
        return publications.findByRequestedByOrderByCreatedAtDescIdDesc(userId);
    }

    public List<PublicationRequest> listForAdmin() {
        return publications.findAllByOrderByCreatedAtDescIdDesc();
    }

    @Transactional
    public PublicationRequest submit(Long userId, SubmitPublicationRequest req) {
        if (req.fileId() == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Thiếu mã tệp cần công bố.");
        }
        String section = "bieumau".equalsIgnoreCase(req.targetSection()) ? "bieumau" : "phanmem";
        String prefix = req.targetPrefix() == null ? "" : req.targetPrefix().strip().replaceAll("^/+|/+$", "");
        if ("bieumau".equals(section) && !banks.names.containsKey(prefix)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn mã ngân hàng hợp lệ trong danh mục.");
        }

        StoredFile source = files.findLockedById(req.fileId())
                .filter(f -> "PERSONAL".equals(f.getScope()) && userId.equals(f.getOwnerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp."));

        if (!"READY".equals(source.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Chỉ được đề xuất công bố tệp đang ở trạng thái sẵn sàng (không phải tệp tạm hoặc thùng rác).");
        }

        FileVersion ver = versions.findByFileIdAndVersionNo(source.getId(), source.getCurrentVersion())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "Không tìm thấy phiên bản hiện hành của tệp."));

        if (publications.findBySourceFileIdAndSourceVersionIdAndStatus(source.getId(), ver.getId(), "PENDING").isPresent()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Phiên bản này đang có đề xuất công bố chờ duyệt.");
        }

        PublicationRequest pr = new PublicationRequest();
        pr.setSourceFileId(source.getId());
        pr.setSourceVersionId(ver.getId());
        pr.setSourceFileName(source.getName());
        pr.setSourceVersionNo(ver.getVersionNo());
        pr.setSourceSize(source.getSize());
        pr.setTargetSection(section);
        pr.setTargetPrefix(prefix);
        pr.setTargetInternal(req.targetInternal());
        pr.setReason(req.reason() != null ? req.reason().strip() : "");
        pr.setStatus("PENDING");
        pr.setRequestedBy(userId);
        pr = publications.saveAndFlush(pr);

        personal.recordEvent(source.getId(), userId, "PUBLICATION_REQUESTED",
                Map.of("publicationId", pr.getId(), "versionNo", ver.getVersionNo(), "targetSection", section));
        return pr;
    }

    @Transactional
    public PublicationRequest withdraw(Long userId, Long publicationId) {
        PublicationRequest pr = publications.findLockedById(publicationId)
                .filter(p -> userId.equals(p.getRequestedBy()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy đề xuất công bố."));
        if (!"PENDING".equals(pr.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Chỉ có thể rút đề xuất đang chờ duyệt.");
        }
        pr.setStatus("CANCELLED");
        pr.setReviewedAt(OffsetDateTime.now());
        publications.saveAndFlush(pr);
        personal.recordEvent(pr.getSourceFileId(), userId, "PUBLICATION_WITHDRAWN", Map.of("publicationId", pr.getId()));
        return pr;
    }

    public FileVersion getPendingVersionForAdminPreview(Long publicationId) {
        PublicationRequest pr = publications.findById(publicationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy đề xuất công bố."));
        if (!"PENDING".equals(pr.getStatus()) || pr.getSourceVersionId() == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Chỉ được xem trước bản gửi duyệt đang ở trạng thái chờ.");
        }
        return versions.findById(pr.getSourceVersionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Phiên bản gửi duyệt không còn tồn tại."));
    }

    @Transactional
    public PublicationRequest decide(Long adminId, Long publicationId, DecisionRequest req, String ip) {
        PublicationRequest pr = publications.findLockedById(publicationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy đề xuất công bố."));
        if (!"PENDING".equals(pr.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Đề xuất này đã được xử lý trước đó.");
        }

        OffsetDateTime now = OffsetDateTime.now();
        if (!req.approve()) {
            pr.setStatus("REJECTED");
            pr.setDecisionReason(req.reason() != null ? req.reason().strip() : "");
            pr.setReviewedBy(adminId);
            pr.setReviewedAt(now);
            publications.saveAndFlush(pr);
            personal.recordEvent(pr.getSourceFileId(), adminId, "PUBLICATION_REJECTED",
                    Map.of("publicationId", pr.getId(), "reason", pr.getDecisionReason()));
            activityEvents.publishEvent(new ActivityEvent(adminId, "Từ chối công bố tài liệu",
                    "#" + pr.getId() + " · " + pr.getSourceFileName(), ip));
            return pr;
        }

        if (pr.getSourceFileId() == null || pr.getSourceVersionId() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Bản nguồn không còn tồn tại.");
        }

        StoredFile source = files.findLockedById(pr.getSourceFileId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "Bản nguồn không còn tồn tại."));
        if (!"READY".equals(source.getStatus()) || !"PERSONAL".equals(source.getScope())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp nguồn không còn ở trạng thái sẵn sàng.");
        }

        var owner = users.findById(pr.getRequestedBy())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "Tài khoản đề xuất không còn tồn tại."));
        if (!owner.isActive()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tài khoản đề xuất đã bị khóa.");
        }

        FileVersion currentVer = versions.findByFileIdAndVersionNo(source.getId(), source.getCurrentVersion())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "Không tìm thấy phiên bản hiện hành."));
        if (!currentVer.getId().equals(pr.getSourceVersionId())) {
            throw new BusinessException(ErrorCode.CONFLICT, "Tệp nguồn đã thay đổi phiên bản. Không thể duyệt đề xuất cũ.");
        }

        String targetKey = "library/" + UUID.randomUUID();
        adapter.copyObject(currentVer.getMinioKey(), targetKey);
        cleanupJob.enqueueCleanupOnRollback(targetKey);

        try {
            StoredFile published = new StoredFile();
            published.setSection(pr.getTargetSection());
            published.setPrefixPath(pr.getTargetPrefix());
            published.setName(source.getName());
            published.setMime(source.getMime());
            published.setSize(currentVer.getSize());
            published.setMinioKey(targetKey);
            published.setInternal(pr.isTargetInternal());
            published.setReady(true);
            published.setScope(pr.isTargetInternal() ? "INTERNAL" : "SHARED");
            published.setOwnerId(null);
            published.setStatus("READY");
            published.setCurrentVersion(1);
            published.setSourceModule("PUBLICATION");
            published.setCreatedBy(adminId);
            published.setCreatedAt(now);
            published = files.saveAndFlush(published);

            FileVersion targetV1 = new FileVersion();
            targetV1.setFileId(published.getId());
            targetV1.setVersionNo(1);
            targetV1.setMinioKey(targetKey);
            targetV1.setSize(published.getSize());
            targetV1.setCreatedBy(adminId);
            targetV1.setCreatedAt(now);
            versions.saveAndFlush(targetV1);

            pr.setStatus("APPROVED");
            pr.setTargetFileId(published.getId());
            pr.setDecisionReason(req.reason() != null ? req.reason().strip() : "");
            pr.setReviewedBy(adminId);
            pr.setReviewedAt(now);
            publications.saveAndFlush(pr);

            personal.recordEvent(source.getId(), adminId, "PUBLICATION_APPROVED",
                    Map.of("publicationId", pr.getId(), "targetFileId", published.getId()));
            activityEvents.publishEvent(new ActivityEvent(adminId, "Duyệt công bố tài liệu",
                    "#" + pr.getId() + " → #" + published.getId() + " (" + published.getName() + ")", ip));
            return pr;
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                cleanupJob.enqueueCleanupInNewTx(targetKey, 0);
            }
            throw ex;
        }
    }
}
