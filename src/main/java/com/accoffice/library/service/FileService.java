package com.accoffice.library.service;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.library.dto.request.PresignUploadRequest;
import com.accoffice.library.dto.response.FileItemResponse;
import com.accoffice.library.dto.response.PresignUploadResponse;
import com.accoffice.library.model.StoredFile;
import com.accoffice.library.repository.StoredFileRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class FileService {

    private final StoredFileRepository fileRepository;
    private final MinioStorageService minioStorageService;
    private final ApplicationEventPublisher eventPublisher;

    public FileService(
            StoredFileRepository fileRepository,
            MinioStorageService minioStorageService,
            ApplicationEventPublisher eventPublisher
    ) {
        this.fileRepository = fileRepository;
        this.minioStorageService = minioStorageService;
        this.eventPublisher = eventPublisher;
    }

    public List<FileItemResponse> listBySection(String section) {
        return fileRepository.findBySectionOrderByPrefixPathAscNameAsc(section).stream()
                .map(f -> new FileItemResponse(
                        f.getId(), f.getSection(), f.getPrefixPath(), f.getName(),
                        f.getMime(), f.getSize(), f.isInternal(), f.getCreatedAt()
                ))
                .toList();
    }

    @Transactional
    public PresignUploadResponse createPresignedUpload(PresignUploadRequest req, Long userId, String ip) {
        minioStorageService.ensureBucketExists();
        String cleanPrefix = req.prefixPath() == null ? "" : req.prefixPath().replaceAll("^/+|/+$", "");
        String objectKey = cleanPrefix.isEmpty()
                ? req.section() + "/" + UUID.randomUUID() + "_" + req.fileName()
                : req.section() + "/" + cleanPrefix + "/" + UUID.randomUUID() + "_" + req.fileName();

        StoredFile entity = new StoredFile();
        entity.setSection(req.section());
        entity.setPrefixPath(cleanPrefix);
        entity.setName(req.fileName());
        entity.setMime(req.mime());
        entity.setSize(req.size());
        entity.setMinioKey(objectKey);
        entity.setInternal(req.internal());
        entity.setCreatedBy(userId);
        fileRepository.save(entity);

        String uploadUrl = minioStorageService.presignPutUrl(objectKey, 30);
        eventPublisher.publishEvent(new ActivityEvent(userId, "Upload tệp MinIO", objectKey, ip));
        return new PresignUploadResponse(objectKey, uploadUrl);
    }

    public String getDownloadUrl(Long fileId) {
        StoredFile file = fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp"));
        return minioStorageService.presignGetUrl(file.getMinioKey(), 15);
    }

    @Transactional
    public void deleteFile(Long fileId, Long userId, String ip) {
        StoredFile file = fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp"));
        minioStorageService.deleteObject(file.getMinioKey());
        fileRepository.delete(file);
        eventPublisher.publishEvent(new ActivityEvent(userId, "Xóa tệp MinIO", file.getName(), ip));
    }
}
