package com.accoffice.auth.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ChangePasswordRequest(
        @NotBlank(message = "Mật khẩu cũ không được để trống") String oldPassword,
        @NotBlank @Size(min = 8, message = "Mật khẩu mới tối thiểu 8 ký tự") String newPassword
) {
}
