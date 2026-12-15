package com.accoffice.auth.dto.response;

public record LoginResponse(
        String accessToken,
        UserProfileResponse user
) {
}
