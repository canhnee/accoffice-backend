package com.accoffice.auth.service;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import java.nio.charset.StandardCharsets;

public final class PasswordPolicy {
    private PasswordPolicy() {}

    public static void check(String password) {
        if (password == null || password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 72
                || password.chars().noneMatch(Character::isUpperCase)
                || password.chars().noneMatch(Character::isLowerCase)
                || password.chars().noneMatch(Character::isDigit)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT,
                    "Mật khẩu cần ít nhất 8 ký tự, có chữ hoa, chữ thường và số, tối đa 72 byte.");
        }
    }
}
