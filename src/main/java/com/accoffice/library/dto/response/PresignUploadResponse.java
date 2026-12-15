package com.accoffice.library.dto.response;

public record PresignUploadResponse(
        String objectKey,
        String uploadUrl
) {
}
