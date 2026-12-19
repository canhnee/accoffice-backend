package com.accoffice.ai.controller;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.accoffice.ai.usage.AiQuotaPolicyService;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AiQuotaRequestValidationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private AiQuotaPolicyService quotaPolicy;
    private AdminAiController controller;
    private final UserPrincipal admin = new UserPrincipal(1L, "admin", "ADMIN", true, null);

    @BeforeEach
    void setUp() {
        quotaPolicy = mock(AiQuotaPolicyService.class);
        controller = new AdminAiController(mock(AiGatewayClient.class), mock(AiKnowledgeService.class),
                new AiProperties(), mock(JdbcClient.class), quotaPolicy, mock(AiUsageService.class));
    }

    @Test
    void previewRejectsValuesOutsideContractBeforeCallingPolicyService() throws Exception {
        for (String request : new String[] {
                "{\"chatDailyLimit\":-1,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":100001,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":1.5,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":\"12\",\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":true,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":null,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null,\"version\":\"1\"}",
                "{\"chatDailyLimit\":12,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":9007199254740992,\"version\":\"1\"}",
                "{\"chatDailyLimit\":12,\"ocrDailyLimit\":10,\"chatDailyTokenLimit\":null}"
        }) {
            assertInvalid(() -> controller.preview(read(request)));
        }
        verifyNoInteractions(quotaPolicy);
    }

    @Test
    void defaultUpdateRejectsFractionalAndNullRequiredLimitsBeforeWriting() throws Exception {
        assertInvalid(() -> controller.updateDefaults(read("""
                {"chatDailyLimit":12.7,"ocrDailyLimit":10,"chatDailyTokenLimit":null,"version":"1"}
                """), admin));
        assertInvalid(() -> controller.updateDefaults(read("""
                {"chatDailyLimit":12,"ocrDailyLimit":null,"chatDailyTokenLimit":null,"version":"1"}
                """), admin));
        verifyNoInteractions(quotaPolicy);
    }

    @Test
    void accountUpdateRejectsFractionalQuotaWithoutPartialWrite() throws Exception {
        assertInvalid(() -> controller.quota(7L, read("""
                {"chatDailyLimit":12.7,"ocrDailyLimit":10,"chatDailyTokenLimit":null,"enabled":true,"version":"1:0"}
                """), admin));
        verifyNoInteractions(quotaPolicy);
    }

    private JsonNode read(String value) throws Exception {
        return mapper.readTree(value);
    }

    private static void assertInvalid(ThrowingAction action) {
        BusinessException error = assertThrows(BusinessException.class, action::run);
        assertEquals(ErrorCode.INVALID_INPUT, error.getErrorCode());
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }
}
