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

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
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

    @Test void parsesInvoiceFieldsAsStringsAndLeavesMissingFieldsBlank() {
        var fields = AiOcrService.parseInvoice("{\"invoiceNumber\":\"0000123\",\"invoiceSeries\":\"01GTKT0/001\",\"subtotal\":\"001.200\",\"vatAmount\":\"\",\"totalAmount\":\"001.320\",\"extra\":\"ignored\"}");

        assertEquals(10, fields.size());
        assertEquals("0000123", fields.get("invoiceNumber"));
        assertEquals("01GTKT0/001", fields.get("invoiceSeries"));
        assertEquals("001.200", fields.get("subtotal"));
        assertEquals("001.320", fields.get("totalAmount"));
        assertEquals("", fields.get("vatAmount"));
        assertFalse(fields.containsKey("extra"));
    }

    @Test void invoiceRequiresExactlyOneFileBeforeReservingUsage() {
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        AiOcrService service = new AiOcrService(properties, gateway, usage, new ObjectMapper());
        var files = List.<org.springframework.web.multipart.MultipartFile>of(
                new MockMultipartFile("files", "one.png", "image/png", new byte[]{1}),
                new MockMultipartFile("files", "two.png", "image/png", new byte[]{1}));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.extract(files, AiOcrService.INVOICE, true, 10L, UUID.randomUUID()));
        assertTrue(error.getMessage().contains("đúng 1 tệp"));
        verifyNoInteractions(gateway, usage);
    }

    @Test void extractsInvoiceWithDedicatedPromptAndWhitelist() throws Exception {
        byte[] imageBytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", out);
            imageBytes = out.toByteArray();
        }
        AiProperties properties = new AiProperties();
        properties.setOcrModel("mock-vision");
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        when(usage.reserve(anyLong(), any(), isNull(), eq("OCR")))
                .thenReturn(new AiUsageService.Reservation(UUID.randomUUID(), null, "RESERVED", false));
        when(gateway.completeContent(anyList(), any(), anyInt())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked") List<Map<String,Object>> content = invocation.getArgument(1);
            assertEquals(1, content.stream().filter(part -> "image_url".equals(part.get("type"))).count());
            String prompt = content.get(0).get("text").toString();
            assertTrue(prompt.contains("\"invoiceNumber\":\"\""));
            assertTrue(prompt.contains("\"totalAmount\":\"\""));
            assertTrue(prompt.contains("Giữ nguyên số 0 ở đầu"));
            return new AiGatewayClient.Completion("{\"invoiceNumber\":\"000123\",\"subtotal\":\"001.500\",\"unlisted\":\"value\"}", "mock-vision", 10, 3);
        });

        var result = new AiOcrService(properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "invoice.png", "image/png", imageBytes)),
                AiOcrService.INVOICE, true, 10L, UUID.randomUUID());

        assertEquals(AiOcrService.INVOICE, result.documentType());
        assertEquals(10, result.fields().size());
        assertEquals("000123", result.fields().get("invoiceNumber"));
        assertEquals("001.500", result.fields().get("subtotal"));
        assertEquals("", result.fields().get("vatAmount"));
        assertFalse(result.fields().containsKey("unlisted"));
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
