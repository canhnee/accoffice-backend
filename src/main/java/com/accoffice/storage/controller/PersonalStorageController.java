package com.accoffice.storage.controller;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.FileContentValidator;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.PersonalStorageService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/me")
@RequiredArgsConstructor
public class PersonalStorageController {

    private final PersonalStorageService personal;
    private final MinioStorageAdapter adapter;

    public record FolderCreateRequest(Long parentId, @NotBlank @Size(max = 255) String name) {}
    public record FolderPatchRequest(Long parentId, boolean moveToRoot, @Size(max = 255) String name) {}
    public record CleanupPreviewRequest(String scope) {}
    public record CleanupConfirmRequest(@NotBlank String confirmationToken) {}

    @GetMapping("/storage")
    public ApiResponse<PersonalStorageService.QuotaSummary> storage(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.getQuotaSummary(actor.id()));
    }

    @GetMapping("/folders")
    public ApiResponse<List<PersonalStorageService.FolderDto>> listFolders(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.listFolders(actor.id()));
    }

    @PostMapping("/folders")
    public ApiResponse<PersonalStorageService.FolderDto> createFolder(
            @Valid @RequestBody FolderCreateRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.createFolder(actor.id(), req.parentId(), req.name()));
    }

    @PatchMapping("/folders/{id}")
    public ApiResponse<PersonalStorageService.FolderDto> updateFolder(
            @PathVariable Long id,
            @RequestBody FolderPatchRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.updateFolder(actor.id(), id, req.parentId(), req.moveToRoot(), req.name()));
    }

    @GetMapping("/files")
    public ApiResponse<PersonalStorageService.PersonalFilePage> listFiles(
            @RequestParam(required = false) Long folderId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String sourceModule,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.listFiles(actor.id(), folderId, status, sourceModule, q, page, size));
    }

    @PostMapping("/uploads")
    public ApiResponse<PersonalStorageService.UploadSessionResponse> createUpload(
            @RequestBody PersonalStorageService.CreateUploadRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.createUploadSession(actor.id(), req, idempotencyKey));
    }

    @PostMapping("/uploads/{id}/complete")
    public ApiResponse<PersonalStorageService.PersonalFileDto> completeUpload(
            @PathVariable UUID id,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.completeUpload(actor.id(), id));
    }

    @DeleteMapping("/uploads/{id}")
    public ApiResponse<Void> cancelUpload(
            @PathVariable UUID id,
            @AuthenticationPrincipal UserPrincipal actor) {
        personal.cancelUpload(actor.id(), id);
        return ApiResponse.success(null);
    }

    @PostMapping(value = "/files/save-result", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<PersonalStorageService.PersonalFileDto> saveToolResult(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "folderId", required = false) Long folderId,
            @RequestParam("fileName") String fileName,
            @RequestParam(value = "retention", defaultValue = "PERMANENT") String retention,
            @RequestParam(value = "sourceModule", defaultValue = "SIGN") String sourceModule,
            @RequestParam(value = "conflictPolicy", defaultValue = "RENAME") String conflictPolicy,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @AuthenticationPrincipal UserPrincipal actor) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp kết quả rỗng.");
        }
        byte[] bytes = file.getBytes();
        String effectiveName = (fileName != null && !fileName.isBlank()) ? fileName.strip()
                : (file.getOriginalFilename() != null ? file.getOriginalFilename() : "output");
        String lower = effectiveName.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            FileContentValidator.validatePdf(bytes, effectiveName, file.getContentType(), 50L * 1024 * 1024);
        } else if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif")) {
            FileContentValidator.validateImage(bytes, effectiveName, file.getContentType(), 50L * 1024 * 1024);
        }
        return ApiResponse.success(personal.saveBytesToPersonal(
                actor.id(), folderId, fileName,
                file.getContentType() != null ? file.getContentType() : "application/octet-stream",
                bytes, retention, sourceModule, conflictPolicy, idempotencyKey, null));
    }

    @GetMapping("/files/{id}/content")
    public void downloadFile(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletResponse response) throws IOException {
        var file = personal.getReadablePersonalFile(actor.id(), id);
        try (var stream = adapter.open(file.getMinioKey())) {
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(file.getName(), StandardCharsets.UTF_8).build().toString());
            response.setContentType(file.getMime() != null && !file.getMime().isBlank() ? file.getMime() : "application/octet-stream");
            response.setContentLengthLong(file.getSize());
            stream.transferTo(response.getOutputStream());
        }
    }

    @PatchMapping("/files/{id}")
    public ApiResponse<PersonalStorageService.PersonalFileDto> updateFile(
            @PathVariable Long id,
            @RequestBody PersonalStorageService.UpdateFileRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.updateFile(actor.id(), id, req));
    }

    @PostMapping("/trash")
    public ApiResponse<Map<String, Integer>> moveToTrash(
            @RequestBody PersonalStorageService.TrashMoveRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.moveToTrash(actor.id(), req));
    }

    @GetMapping("/trash")
    public ApiResponse<PersonalStorageService.TrashListResponse> listTrash(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.listTrash(actor.id(), page, size));
    }

    @PostMapping("/trash/{id}/restore")
    public ApiResponse<Void> restoreTrash(
            @PathVariable Long id,
            @RequestParam(defaultValue = "FILE") String type,
            @RequestBody(required = false) PersonalStorageService.RestoreRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        personal.restoreFromTrash(actor.id(), type, id, req);
        return ApiResponse.success(null);
    }

    @DeleteMapping("/trash/{id}")
    public ApiResponse<Map<String, Long>> purgeTrash(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor) {
        long freed = personal.purgeFilePermanent(actor.id(), id);
        return ApiResponse.success(Map.of("freedBytes", freed));
    }

    @PostMapping("/cleanup/preview")
    public ApiResponse<PersonalStorageService.CleanupPreviewResponse> previewCleanup(
            @RequestBody(required = false) CleanupPreviewRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.previewCleanup(actor.id(), req != null ? req.scope() : "TEMPORARY"));
    }

    @PostMapping("/cleanup/confirm")
    public ApiResponse<PersonalStorageService.CleanupConfirmResponse> confirmCleanup(
            @Valid @RequestBody CleanupConfirmRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.confirmCleanup(actor.id(), req.confirmationToken()));
    }

    @PostMapping("/drafts")
    public ApiResponse<PersonalStorageService.PersonalFileDto> saveDraft(
            @RequestBody PersonalStorageService.DocDraftRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.saveOrUpdateDocDraft(actor.id(), req));
    }

    @GetMapping("/drafts/{id}")
    public ApiResponse<JsonNode> getDraft(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(personal.getDocDraftPayload(actor.id(), id));
    }
}
