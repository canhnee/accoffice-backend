package com.accoffice.library.dto.response;

public record PresignUploadResponse(
        Long id,
        String objectKey,
        String uploadUrl
) {
}
