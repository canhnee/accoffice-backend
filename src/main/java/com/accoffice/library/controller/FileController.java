package com.accoffice.library.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.library.dto.request.PresignUploadRequest;
import com.accoffice.library.dto.response.FileItemResponse;
import com.accoffice.library.dto.response.PresignUploadResponse;
import com.accoffice.library.service.FileService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
public class FileController {

    private final FileService fileService;

    public FileController(FileService fileService) {
        this.fileService = fileService;
    }

    @GetMapping
    public ApiResponse<List<FileItemResponse>> list(@RequestParam(defaultValue = "phanmem") String section) {
        return ApiResponse.success(fileService.listBySection(section));
    }

    @PostMapping("/presign")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<PresignUploadResponse> presignUpload(
            @Valid @RequestBody PresignUploadRequest request,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest http
    ) {
        return ApiResponse.success(fileService.createPresignedUpload(request, principal.id(), http.getRemoteAddr()));
    }

    @GetMapping("/{id}/download-url")
    public ApiResponse<Map<String, String>> downloadUrl(@PathVariable Long id) {
        return ApiResponse.success(Map.of("url", fileService.getDownloadUrl(id)));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Void> delete(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal principal,
            HttpServletRequest http
    ) {
        fileService.deleteFile(id, principal.id(), http.getRemoteAddr());
        return ApiResponse.success(null);
    }
}
