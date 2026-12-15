package com.accoffice.library.dto.response;

import java.time.OffsetDateTime;

public record FileItemResponse(
        Long id,
        String section,
        String prefixPath,
        String name,
        String mime,
        long size,
        boolean internal,
        OffsetDateTime createdAt
) {
}
