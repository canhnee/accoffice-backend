package com.accoffice.auth.dto.response;

public record UserProfileResponse(
        Long id,
        String username,
        String fullName,
        String role
) {
}
