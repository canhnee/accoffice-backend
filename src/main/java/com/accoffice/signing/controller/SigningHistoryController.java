package com.accoffice.signing.controller;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.signing.model.SigningHistory;
import com.accoffice.signing.repository.SigningHistoryRepository;
import com.accoffice.storage.PersonalStorageService;
import com.accoffice.storage.StorageCoreService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/signing/history")
@RequiredArgsConstructor
public class SigningHistoryController {

    private final SigningHistoryRepository histories;
    private final StorageCoreService storage;
    private final PersonalStorageService personal;

    public record HistoryItem(
            Long id,
            String tool,
            String filename,
            String detail,
            String mime,
            long size,
            boolean hasFile,
            Long fileId,
            OffsetDateTime createdAt
    ) {
        static HistoryItem from(SigningHistory entity) {
            return new HistoryItem(
                    entity.getId(),
                    entity.getTool(),
                    entity.getFilename(),
                    entity.getDetail(),
                    entity.getMime(),
                    entity.getSize(),
                    entity.getFileId() != null || (entity.getMinioKey() != null && !entity.getMinioKey().isBlank()),
                    entity.getFileId(),
                    entity.getCreatedAt()
            );
        }
    }

    public record RenameRequest(@NotBlank @Size(max = 255) String filename) {}

    public record CreateHistoryRequest(
            @NotBlank @Size(max = 60) String tool,
            @NotBlank @Size(max = 255) String filename,
            @Size(max = 1000) String detail,
            Long size,
            @Size(max = 150) String mime
    ) {}

    @GetMapping
    public ApiResponse<List<HistoryItem>> list(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(
                histories.findTop50ByUserIdOrderByCreatedAtDescIdDesc(actor.id())
                        .stream()
                        .map(HistoryItem::from)
                        .toList()
        );
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<HistoryItem> createMetadata(
            @Valid @RequestBody CreateHistoryRequest input,
            @AuthenticationPrincipal UserPrincipal actor
    ) {
        return ApiResponse.success(saveMetadataOnly(
                actor.id(),
                input.tool(),
                input.filename(),
                input.detail(),
                input.size(),
                input.mime()
        ));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<HistoryItem> create(
            @RequestParam("tool") String tool,
            @RequestParam("filename") String filename,
            @RequestParam(value = "detail", defaultValue = "") String detail,
            @RequestParam(value = "size", required = false) Long size,
            @RequestParam(value = "file", required = false) MultipartFile file,
            @AuthenticationPrincipal UserPrincipal actor
    ) {
        long safeSize = size != null && size >= 0 ? size : (file != null ? Math.max(0L, file.getSize()) : 0L);
        String mime = (file != null && file.getContentType() != null && !file.getContentType().isBlank())
                ? file.getContentType()
                : "application/pdf";
        // Phase 0: never auto-upload PDF content to MinIO; record metadata only.
        return ApiResponse.success(saveMetadataOnly(actor.id(), tool, filename, detail, safeSize, mime));
    }

    private HistoryItem saveMetadataOnly(
            Long userId,
            String tool,
            String filename,
            String detail,
            Long size,
            String mime
    ) {
        String cleanTool = sanitizeShort(tool, 60);
        if (cleanTool.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Thiếu tên công cụ.");
        }
        String safeName = sanitizeFilename(filename);

        var entity = new SigningHistory();
        entity.setUserId(userId);
        entity.setTool(cleanTool);
        entity.setFilename(safeName);
        entity.setDetail(detail == null ? "" : detail.strip());
        entity.setMime(mime != null && !mime.isBlank() ? sanitizeShort(mime, 150) : "application/pdf");
        entity.setSize(size != null && size >= 0 ? size : 0L);
        entity.setMinioKey(null);
        return HistoryItem.from(histories.saveAndFlush(entity));
    }

    @PatchMapping("/{id}")
    public ApiResponse<HistoryItem> rename(
            @PathVariable Long id,
            @Valid @RequestBody RenameRequest input,
            @AuthenticationPrincipal UserPrincipal actor
    ) {
        var entity = histories.findByIdAndUserId(id, actor.id())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy mục lịch sử."));
        entity.setFilename(sanitizeFilename(input.filename()));
        return ApiResponse.success(HistoryItem.from(histories.saveAndFlush(entity)));
    }

    @GetMapping("/{id}/content")
    public void download(
            @PathVariable Long id,
            @RequestParam(value = "filename", required = false) String requestedName,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletResponse response
    ) throws IOException {
        var entity = histories.findByIdAndUserId(id, actor.id())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy mục lịch sử."));
        String objectKey = entity.getFileId() != null
                ? personal.getReadablePersonalFile(actor.id(), entity.getFileId()).getMinioKey()
                : entity.getMinioKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Mục lịch sử này không có tệp lưu trữ.");
        }
        String downloadName = (requestedName != null && !requestedName.isBlank())
                ? sanitizeFilename(requestedName)
                : entity.getFilename();

        try (var stream = storage.openObject(objectKey)) {
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(downloadName, StandardCharsets.UTF_8).build().toString());
            response.setContentType(entity.getMime() != null && !entity.getMime().isBlank()
                    ? entity.getMime()
                    : "application/octet-stream");
            if (entity.getSize() > 0) {
                response.setContentLengthLong(entity.getSize());
            }
            stream.transferTo(response.getOutputStream());
        }
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ApiResponse<Void> deleteOne(@PathVariable Long id, @AuthenticationPrincipal UserPrincipal actor) {
        var entity = histories.findByIdAndUserId(id, actor.id())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy mục lịch sử."));
        String key = entity.getMinioKey();
        histories.delete(entity);
        if (key != null && !key.isBlank()) {
            storage.enqueueCleanup(key, 0);
        }
        return ApiResponse.success(null);
    }

    @DeleteMapping
    @Transactional
    public ApiResponse<Void> clearAll(@AuthenticationPrincipal UserPrincipal actor) {
        var items = histories.findAllByUserId(actor.id());
        for (var item : items) {
            String key = item.getMinioKey();
            if (key != null && !key.isBlank()) {
                storage.enqueueCleanup(key, 0);
            }
        }
        histories.deleteAllInBatch(items);
        return ApiResponse.success(null);
    }

    private static String sanitizeShort(String value, int maxLen) {
        if (value == null) return "";
        String trimmed = value.strip();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tên tệp không hợp lệ.");
        }
        String cleaned = raw.strip()
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "-")
                .replaceAll("\\s+", " ");
        if (cleaned.isBlank() || cleaned.equals(".") || cleaned.equals("..")) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tên tệp không hợp lệ.");
        }
        return cleaned.length() <= 255 ? cleaned : cleaned.substring(0, 255);
    }
}
