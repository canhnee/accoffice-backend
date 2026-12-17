package com.accoffice.storage.controller;

import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.storage.MinioStorageAdapter;
import com.accoffice.storage.PublicationService;
import com.accoffice.storage.model.FileVersion;
import com.accoffice.storage.model.PublicationRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequiredArgsConstructor
public class PublicationController {

    private final PublicationService publications;
    private final MinioStorageAdapter adapter;

    @PostMapping("/api/me/publications")
    public ApiResponse<PublicationRequest> submit(
            @RequestBody PublicationService.SubmitPublicationRequest req,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(publications.submit(actor.id(), req));
    }

    @GetMapping("/api/me/publications")
    public ApiResponse<List<PublicationRequest>> listMine(@AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(publications.listMine(actor.id()));
    }

    @DeleteMapping("/api/me/publications/{id}")
    public ApiResponse<PublicationRequest> withdraw(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(publications.withdraw(actor.id(), id));
    }

    @GetMapping("/api/admin/storage/publications")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<List<PublicationRequest>> listAdmin() {
        return ApiResponse.success(publications.listForAdmin());
    }

    @GetMapping("/api/admin/storage/publications/{id}/content")
    @PreAuthorize("hasRole('ADMIN')")
    public void previewSubmittedVersion(
            @PathVariable Long id,
            HttpServletResponse response) throws IOException {
        FileVersion ver = publications.getPendingVersionForAdminPreview(id);
        try (var stream = adapter.open(ver.getMinioKey())) {
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename("publication-" + id + "-v" + ver.getVersionNo(), StandardCharsets.UTF_8)
                    .build().toString());
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(ver.getSize());
            stream.transferTo(response.getOutputStream());
        }
    }

    @PostMapping("/api/admin/storage/publications/{id}/decision")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<PublicationRequest> decide(
            @PathVariable Long id,
            @RequestBody PublicationService.DecisionRequest req,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest http) {
        return ApiResponse.success(publications.decide(actor.id(), id, req, http.getRemoteAddr()));
    }
}
