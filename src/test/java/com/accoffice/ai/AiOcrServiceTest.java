package com.accoffice.ai;

import com.accoffice.ai.ocr.AiOcrService;
import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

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

    @Test void rendersEveryPdfPageAndMapsIdentityFieldsUsingMockGateway() throws Exception {
        byte[] pdfBytes;
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage()); pdf.addPage(new PDPage()); pdf.save(out); pdfBytes = out.toByteArray();
        }
        AiProperties properties = new AiProperties(); properties.setOcrModel("mock-vision");
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        when(usage.reserve(anyLong(), any(), isNull(), eq("OCR")))
                .thenReturn(new AiUsageService.Reservation(UUID.randomUUID(), null, "RESERVED", false));
        when(gateway.completeContent(anyList(), any(), anyInt())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked") List<Map<String,Object>> content = invocation.getArgument(1);
            assertEquals(2, content.stream().filter(part -> "image_url".equals(part.get("type"))).count());
            assertTrue(content.stream().filter(part -> "image_url".equals(part.get("type"))).allMatch(part ->
                    ((Map<?,?>)part.get("image_url")).get("url").toString().startsWith("data:image/png;base64,")));
            return new AiGatewayClient.Completion("```json\n{\"idNumber\":\"012345678901\",\"dateOfBirth\":\"01/01/1990\"}\n```", "mock-vision", 12, 4);
        });
        var service = new AiOcrService(properties, gateway, usage, new ObjectMapper());
        var result = service.extract(List.of(new MockMultipartFile("files", "id.pdf", "application/pdf", pdfBytes)),
                AiOcrService.IDENTITY_CARD, true, 10L, UUID.randomUUID());
        assertEquals("012345678901", result.fields().get("idNumber"));
        assertEquals("01/01/1990", result.fields().get("dateOfBirth"));
        verify(usage).finish(eq(10L), any(), eq("SUCCEEDED"), eq("mock-vision"), eq(12L), eq(4L), isNull());
    }
}
