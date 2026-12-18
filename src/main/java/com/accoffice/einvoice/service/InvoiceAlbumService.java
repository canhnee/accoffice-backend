package com.accoffice.einvoice.service;

import com.accoffice.common.event.ActivityEvent;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.einvoice.dto.InvoiceAlbumItemResponse;
import com.accoffice.einvoice.dto.InvoiceAlbumMetadata;
import com.accoffice.einvoice.model.InvoiceAlbumItem;
import com.accoffice.einvoice.repository.InvoiceAlbumItemRepository;
import com.accoffice.storage.FileContentValidator;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.StorageCleanupJob;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class InvoiceAlbumService {

    private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;
    private static final long MAX_PDF_BYTES = 50L * 1024 * 1024;

    public record BinaryStream(String filename, String contentType, Long size, InputStream stream) {}

    private final InvoiceAlbumItemRepository repository;
    private final MinioStorageAdapter storageAdapter;
    private final StorageCleanupJob cleanupJob;
    private final ApplicationEventPublisher events;

    @Transactional(readOnly = true)
    public List<InvoiceAlbumItemResponse> list(String provider, String groupName, String q) {
        String p = provider == null ? "" : provider.strip();
        String g = groupName == null ? "" : groupName.strip();
        String query = q == null ? "" : q.strip();
        return repository.search(p, g, query).stream()
                .map(InvoiceAlbumItemResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public BinaryStream openImage(Long id) {
        InvoiceAlbumItem item = getItem(id);
        if (item.getSampleImageKey() == null || item.getSampleImageKey().isBlank()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Mẫu hóa đơn chưa có ảnh xem trước.");
        }
        String mime = (item.getSampleImageMime() != null && !item.getSampleImageMime().isBlank())
                ? item.getSampleImageMime()
                : "application/octet-stream";
        String name = (item.getSampleImageName() != null && !item.getSampleImageName().isBlank())
                ? item.getSampleImageName()
                : "sample-image";
        return new BinaryStream(name, mime, null, storageAdapter.open(item.getSampleImageKey()));
    }

    @Transactional(readOnly = true)
    public BinaryStream openQuotePdf(Long id) {
        InvoiceAlbumItem item = getItem(id);
        if (item.getQuotePdfKey() == null || item.getQuotePdfKey().isBlank()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Mẫu hóa đơn chưa có tệp báo giá PDF.");
        }
        String name = (item.getQuotePdfName() != null && !item.getQuotePdfName().isBlank())
                ? item.getQuotePdfName()
                : "bao-gia.pdf";
        return new BinaryStream(name, "application/pdf", item.getQuotePdfSize(), storageAdapter.open(item.getQuotePdfKey()));
    }

    @Transactional
    public InvoiceAlbumItemResponse create(
            InvoiceAlbumMetadata metadata,
            MultipartFile image,
            MultipartFile quotePdf,
            UserPrincipal actor,
            String ip
    ) {
        ValidatedImage validatedImage = validateImage(image);
        ValidatedPdf validatedPdf = validatePdf(quotePdf);

        List<String> uploadedKeys = new ArrayList<>();
        try {
            InvoiceAlbumItem item = new InvoiceAlbumItem();
            applyMetadata(item, metadata, actor.id());

            if (validatedImage != null) {
                String key = "einvoice-album/images/" + UUID.randomUUID() + "-" + sanitizeFilename(validatedImage.filename());
                storageAdapter.putBytes(key, validatedImage.bytes(), validatedImage.mime(), "Không thể lưu ảnh mẫu hóa đơn lên MinIO.");
                cleanupJob.enqueueCleanupOnRollback(key);
                uploadedKeys.add(key);
                item.setSampleImageKey(key);
                item.setSampleImageName(validatedImage.filename());
                item.setSampleImageMime(validatedImage.mime());
            }

            if (validatedPdf != null) {
                String key = "einvoice-album/quotes/" + UUID.randomUUID() + "-" + sanitizeFilename(validatedPdf.filename());
                storageAdapter.putBytes(key, validatedPdf.bytes(), "application/pdf", "Không thể lưu tệp báo giá PDF lên MinIO.");
                cleanupJob.enqueueCleanupOnRollback(key);
                uploadedKeys.add(key);
                item.setQuotePdfKey(key);
                item.setQuotePdfName(validatedPdf.filename());
                item.setQuotePdfSize((long) validatedPdf.bytes().length);
            }

            InvoiceAlbumItem saved = repository.saveAndFlush(item);
            events.publishEvent(new ActivityEvent(
                    actor.id(),
                    "CREATE_INVOICE_ALBUM",
                    "Thêm mẫu hóa đơn #" + saved.getId() + " (" + saved.getProvider() + " - " + saved.getTitle() + ")",
                    ip
            ));
            return InvoiceAlbumItemResponse.from(saved);
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                for (String key : uploadedKeys) {
                    cleanupJob.enqueueCleanupInNewTx(key, 0);
                }
            }
            throw ex;
        }
    }

    @Transactional
    public InvoiceAlbumItemResponse update(
            Long id,
            InvoiceAlbumMetadata metadata,
            MultipartFile image,
            MultipartFile quotePdf,
            UserPrincipal actor,
            String ip
    ) {
        InvoiceAlbumItem item = getItem(id);
        ValidatedImage validatedImage = validateImage(image);
        ValidatedPdf validatedPdf = validatePdf(quotePdf);

        List<String> newlyUploadedKeys = new ArrayList<>();
        List<String> keysToDeleteAfterSave = new ArrayList<>();

        try {
            applyMetadata(item, metadata, actor.id());

            if (validatedImage != null) {
                if (item.getSampleImageKey() != null && !item.getSampleImageKey().isBlank()) {
                    keysToDeleteAfterSave.add(item.getSampleImageKey());
                }
                String key = "einvoice-album/images/" + UUID.randomUUID() + "-" + sanitizeFilename(validatedImage.filename());
                storageAdapter.putBytes(key, validatedImage.bytes(), validatedImage.mime(), "Không thể lưu ảnh mẫu hóa đơn lên MinIO.");
                cleanupJob.enqueueCleanupOnRollback(key);
                newlyUploadedKeys.add(key);
                item.setSampleImageKey(key);
                item.setSampleImageName(validatedImage.filename());
                item.setSampleImageMime(validatedImage.mime());
            } else if (Boolean.TRUE.equals(metadata.removeImage())) {
                if (item.getSampleImageKey() != null && !item.getSampleImageKey().isBlank()) {
                    keysToDeleteAfterSave.add(item.getSampleImageKey());
                }
                item.setSampleImageKey(null);
                item.setSampleImageName(null);
                item.setSampleImageMime(null);
            }

            if (validatedPdf != null) {
                if (item.getQuotePdfKey() != null && !item.getQuotePdfKey().isBlank()) {
                    keysToDeleteAfterSave.add(item.getQuotePdfKey());
                }
                String key = "einvoice-album/quotes/" + UUID.randomUUID() + "-" + sanitizeFilename(validatedPdf.filename());
                storageAdapter.putBytes(key, validatedPdf.bytes(), "application/pdf", "Không thể lưu tệp báo giá PDF lên MinIO.");
                cleanupJob.enqueueCleanupOnRollback(key);
                newlyUploadedKeys.add(key);
                item.setQuotePdfKey(key);
                item.setQuotePdfName(validatedPdf.filename());
                item.setQuotePdfSize((long) validatedPdf.bytes().length);
            } else if (Boolean.TRUE.equals(metadata.removeQuotePdf())) {
                if (item.getQuotePdfKey() != null && !item.getQuotePdfKey().isBlank()) {
                    keysToDeleteAfterSave.add(item.getQuotePdfKey());
                }
                item.setQuotePdfKey(null);
                item.setQuotePdfName(null);
                item.setQuotePdfSize(null);
            }

            InvoiceAlbumItem saved = repository.saveAndFlush(item);
            for (String oldKey : keysToDeleteAfterSave) {
                cleanupJob.enqueueCleanup(oldKey, 0);
            }
            events.publishEvent(new ActivityEvent(
                    actor.id(),
                    "UPDATE_INVOICE_ALBUM",
                    "Cập nhật mẫu hóa đơn #" + saved.getId() + " (" + saved.getProvider() + " - " + saved.getTitle() + ")",
                    ip
            ));
            deleteAfterCommit(keysToDeleteAfterSave);
            return InvoiceAlbumItemResponse.from(saved);
        } catch (RuntimeException ex) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                for (String key : newlyUploadedKeys) {
                    cleanupJob.enqueueCleanupInNewTx(key, 0);
                }
            }
            throw ex;
        }
    }

    @Transactional
    public void delete(Long id, UserPrincipal actor, String ip) {
        InvoiceAlbumItem item = getItem(id);
        List<String> keysToDelete = new ArrayList<>();
        if (item.getSampleImageKey() != null && !item.getSampleImageKey().isBlank()) {
            keysToDelete.add(item.getSampleImageKey());
        }
        if (item.getQuotePdfKey() != null && !item.getQuotePdfKey().isBlank()) {
            keysToDelete.add(item.getQuotePdfKey());
        }

        String summary = item.getProvider() + " - " + item.getTitle();
        repository.delete(item);
        repository.flush();

        for (String oldKey : keysToDelete) {
            cleanupJob.enqueueCleanup(oldKey, 0);
        }
        events.publishEvent(new ActivityEvent(
                actor.id(),
                "DELETE_INVOICE_ALBUM",
                "Xóa mẫu hóa đơn #" + id + " (" + summary + ")",
                ip
        ));
        deleteAfterCommit(keysToDelete);
    }

    private InvoiceAlbumItem getItem(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy mẫu hóa đơn."));
    }

    private void applyMetadata(InvoiceAlbumItem item, InvoiceAlbumMetadata metadata, Long actorId) {
        item.setProvider(metadata.provider().strip());
        item.setGroupName(metadata.groupName() == null ? "" : metadata.groupName().strip());
        item.setTitle(metadata.title().strip());
        item.setDescription(metadata.description() == null ? "" : metadata.description().strip());
        item.setUpdatedBy(actorId);
    }

    private ValidatedImage validateImage(MultipartFile image) {
        if (image == null) {
            return null;
        }
        if (image.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Ảnh mẫu không được để trống.");
        }
        if (image.getSize() > MAX_IMAGE_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Ảnh mẫu vượt quá giới hạn 10MB.");
        }
        String filename = resolveFilename(image.getOriginalFilename(), "sample-image");
        byte[] bytes;
        try {
            bytes = image.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Không đọc được dữ liệu ảnh mẫu.");
        }
        String actualMime = FileContentValidator.validateImage(bytes, filename, image.getContentType(), MAX_IMAGE_BYTES);
        return new ValidatedImage(filename, actualMime, bytes);
    }

    private ValidatedPdf validatePdf(MultipartFile quotePdf) {
        if (quotePdf == null) {
            return null;
        }
        if (quotePdf.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp báo giá PDF không được để trống.");
        }
        if (quotePdf.getSize() > MAX_PDF_BYTES) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp báo giá PDF vượt quá giới hạn 50MB.");
        }
        String filename = resolveFilename(quotePdf.getOriginalFilename(), "bao-gia.pdf");
        byte[] bytes;
        try {
            bytes = quotePdf.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Không đọc được dữ liệu tệp báo giá PDF.");
        }
        FileContentValidator.validatePdf(bytes, filename, quotePdf.getContentType(), MAX_PDF_BYTES);
        return new ValidatedPdf(filename, bytes);
    }

    private String resolveFilename(String original, String fallback) {
        if (original == null || original.isBlank()) {
            return fallback;
        }
        String cleaned = original.replace('\\', '/');
        int idx = cleaned.lastIndexOf('/');
        if (idx >= 0) {
            cleaned = cleaned.substring(idx + 1);
        }
        cleaned = cleaned.strip();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private String sanitizeFilename(String filename) {
        return filename.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private void deleteAfterCommit(List<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        List<String> copy = List.copyOf(keys);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cleanupJob.deleteCommittedKeysBestEffort(copy);
                }
            });
        } else {
            cleanupJob.deleteCommittedKeysBestEffort(copy);
        }
    }

    private record ValidatedImage(String filename, String mime, byte[] bytes) {}

    private record ValidatedPdf(String filename, byte[] bytes) {}
}
