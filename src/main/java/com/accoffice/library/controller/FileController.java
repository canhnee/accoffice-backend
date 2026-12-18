package com.accoffice.library.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.dto.request.FileLocation;
import com.accoffice.library.dto.request.PresignUploadRequest;
import com.accoffice.library.dto.response.FileItemResponse;
import com.accoffice.library.dto.response.PresignUploadResponse;
import com.accoffice.library.service.FileService;
import com.accoffice.library.service.BankDirectory;
import com.accoffice.storage.StorageCoreService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/files")
public class FileController {
    private final FileService files;
    private final BankDirectory banks;

    @GetMapping("/banks")
    public ApiResponse<Map<String, String>> banks() {
        return ApiResponse.success(banks.names);
    }

    private final StorageCoreService storage;

    @GetMapping
    public ApiResponse<List<FileItemResponse>> list(@RequestParam(defaultValue = "phanmem") String section,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(files.listBySection(section, actor));
    }

    @GetMapping("/search")
    public ApiResponse<FileService.FilePageResponse> search(
            @RequestParam(defaultValue = "phanmem") String section,
            @RequestParam(required = false) Boolean internal,
            @RequestParam(required = false) String folder,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String fileType,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(files.search(section, internal, folder, q, fileType, sort, page, size, actor));
    }

    @GetMapping("/folders")
    public ApiResponse<List<String>> folders(
            @RequestParam(defaultValue = "phanmem") String section,
            @RequestParam(required = false) Boolean internal,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(files.listFolders(section, internal, actor));
    }

    @PostMapping("/presign")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<PresignUploadResponse> presign(@Valid @RequestBody PresignUploadRequest input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        return ApiResponse.success(files.createPresignedUpload(input, actor, http.getRemoteAddr()));
    }

    @PostMapping("/{id}/complete")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<FileItemResponse> complete(@PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        return ApiResponse.success(files.complete(id, actor, http.getRemoteAddr()));
    }

    public record FolderMove(@jakarta.validation.constraints.NotBlank String from,
                             @jakarta.validation.constraints.NotBlank String to, boolean internal) {}

    @PatchMapping("/folder")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Integer> moveFolder(@Valid @RequestBody FolderMove input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        return ApiResponse.success(files.moveFolder(input.from(), input.to(), input.internal(), actor, http.getRemoteAddr()));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<FileItemResponse> move(@PathVariable Long id, @Valid @RequestBody FileLocation input,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        return ApiResponse.success(files.move(id, input, actor, http.getRemoteAddr()));
    }

    @GetMapping("/{id}/download-url")
    public ApiResponse<Map<String, String>> downloadUrl(@PathVariable Long id, @AuthenticationPrincipal UserPrincipal actor) {
        files.readable(id, actor);
        return ApiResponse.success(Map.of("url", "/api/files/" + id + "/content"));
    }

    @GetMapping("/{id}/content")
    public void download(@PathVariable Long id, @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http, HttpServletResponse response) throws IOException {
        var file = files.readable(id, actor);
        try (var stream = storage.openObject(file.getMinioKey())) {
            files.log(actor, "Đọc tệp", file, http.getRemoteAddr());
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(file.getName(), StandardCharsets.UTF_8).build().toString());
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(file.getSize());
            stream.transferTo(response.getOutputStream());
        }
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Void> delete(@PathVariable Long id, @RequestParam(defaultValue = "false") boolean cancel,
            @AuthenticationPrincipal UserPrincipal actor, HttpServletRequest http) {
        files.deleteFile(id, cancel, actor, http.getRemoteAddr());
        return ApiResponse.success(null);
    }
}
