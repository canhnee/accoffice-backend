package com.accoffice.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(
        @NotBlank(message = "Tên đăng nhập không được để trống") @Size(max = 254) String username,
        @NotBlank(message = "Mật khẩu không được để trống") @Size(max = 256) String password
) {
}
