package com.accoffice.einvoice.controller;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.security.UserPrincipal;
import com.accoffice.einvoice.dto.InvoiceAlbumItemResponse;
import com.accoffice.einvoice.dto.InvoiceAlbumMetadata;
import com.accoffice.einvoice.service.InvoiceAlbumService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/einvoice/album")
@RequiredArgsConstructor
public class InvoiceAlbumController {

    private final InvoiceAlbumService albumService;
    private final ObjectMapper objectMapper;
    private final Validator validator;

    @GetMapping
    public ApiResponse<List<InvoiceAlbumItemResponse>> list(
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String q
    ) {
        return ApiResponse.success(albumService.list(provider, groupName, q));
    }

    @GetMapping("/{id}/image")
    public void streamImage(@PathVariable Long id, HttpServletResponse response) throws IOException {
        InvoiceAlbumService.BinaryStream binary = albumService.openImage(id);
        try (var stream = binary.stream()) {
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Content-Disposition", ContentDisposition.inline()
                    .filename(binary.filename(), StandardCharsets.UTF_8).build().toString());
            response.setContentType(binary.contentType());
            stream.transferTo(response.getOutputStream());
        }
    }

    @GetMapping("/{id}/quote-pdf")
    public void downloadQuotePdf(@PathVariable Long id, HttpServletResponse response) throws IOException {
        InvoiceAlbumService.BinaryStream binary = albumService.openQuotePdf(id);
        try (var stream = binary.stream()) {
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(binary.filename(), StandardCharsets.UTF_8).build().toString());
            response.setContentType(MediaType.APPLICATION_PDF_VALUE);
            if (binary.size() != null && binary.size() >= 0) {
                response.setContentLengthLong(binary.size());
            }
            stream.transferTo(response.getOutputStream());
        }
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<InvoiceAlbumItemResponse> create(
            @RequestPart("metadata") String metadataRaw,
            @RequestPart(value = "image", required = false) MultipartFile image,
            @RequestPart(value = "quotePdf", required = false) MultipartFile quotePdf,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest request
    ) {
        InvoiceAlbumMetadata metadata = parseAndValidate(metadataRaw);
        return ApiResponse.success(albumService.create(metadata, image, quotePdf, actor, request.getRemoteAddr()));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<InvoiceAlbumItemResponse> update(
            @PathVariable Long id,
            @RequestPart("metadata") String metadataRaw,
            @RequestPart(value = "image", required = false) MultipartFile image,
            @RequestPart(value = "quotePdf", required = false) MultipartFile quotePdf,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest request
    ) {
        InvoiceAlbumMetadata metadata = parseAndValidate(metadataRaw);
        return ApiResponse.success(albumService.update(id, metadata, image, quotePdf, actor, request.getRemoteAddr()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Void> delete(
            @PathVariable Long id,
            @AuthenticationPrincipal UserPrincipal actor,
            HttpServletRequest request
    ) {
        albumService.delete(id, actor, request.getRemoteAddr());
        return ApiResponse.success(null);
    }

    private InvoiceAlbumMetadata parseAndValidate(String metadataRaw) {
        if (metadataRaw == null || metadataRaw.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Thiếu thông tin metadata của mẫu hóa đơn.");
        }
        InvoiceAlbumMetadata metadata;
        try {
            metadata = objectMapper.readValue(metadataRaw, InvoiceAlbumMetadata.class);
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Metadata JSON không hợp lệ.");
        }
        Set<ConstraintViolation<InvoiceAlbumMetadata>> violations = validator.validate(metadata);
        if (!violations.isEmpty()) {
            String msg = violations.stream()
                    .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                    .collect(Collectors.joining("; "));
            throw new BusinessException(ErrorCode.INVALID_INPUT, msg);
        }
        return metadata;
    }
}
