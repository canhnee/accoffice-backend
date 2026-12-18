package com.accoffice.ai;

import com.accoffice.ai.ocr.AiOcrService;
import com.accoffice.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AiOcrServiceTest {
    @Test void acceptsMarkdownFenceAndLeavesUnreadFieldsEmpty() {
        var fields = AiOcrService.parse("```json\n{\"mst\":\"0123456789\",\"companyName\":\"Công ty mẫu\",\"address\":null}\n```");
        assertEquals("0123456789", fields.get("mst"));
        assertEquals("Công ty mẫu", fields.get("companyName"));
        assertEquals("", fields.get("address"));
        assertEquals("", fields.get("representative"));
    }

    @Test void rejectsMalformedResponseWithoutEchoingDocumentContent() {
        BusinessException error = assertThrows(BusinessException.class, () -> AiOcrService.parse("private document text"));
        assertFalse(error.getMessage().contains("private document text"));
    }
}
