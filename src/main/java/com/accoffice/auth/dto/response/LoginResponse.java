package com.accoffice.auth.dto.response;

public record LoginResponse(
        String accessToken,
        String refreshToken,
        UserProfileResponse user
) {
}
