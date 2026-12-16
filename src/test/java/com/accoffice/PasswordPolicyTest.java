package com.accoffice;

import com.accoffice.auth.service.PasswordPolicy;
import com.accoffice.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PasswordPolicyTest {
    @Test
    void requiresUpperLowerDigitAndHonorsBcryptByteLimit() {
        for (String value : new String[]{"Abc123", "abcdefgh1", "ABCDEFGH1", "Password", "Ab1" + "đ".repeat(35)}) {
            assertThrows(BusinessException.class, () -> PasswordPolicy.check(value));
        }
        assertDoesNotThrow(() -> PasswordPolicy.check("KếToán2026"));
    }
}
