package com.accoffice.library.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

public record PresignUploadRequest(
        @NotBlank String section,
        String prefixPath,
        @NotBlank String fileName,
        @NotBlank String mime,
        @Positive long size,
        boolean internal
) {
}
