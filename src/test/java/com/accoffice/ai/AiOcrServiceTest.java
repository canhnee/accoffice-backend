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

    @Test void parsesContractFieldsAsStringsAndWhitelistsKeys() {
        var fields = AiOcrService.parseContract("{\"contractNumber\":\"0000123\",\"contractDate\":\"01/02/2025\",\"partyA\":\"Bên A\",\"partyATaxId\":\"0012345678\",\"partyB\":\"Bên B\",\"partyBTaxId\":\"0098765432\",\"value\":\"001.500.000\",\"startDate\":\"01/03/2025\",\"endDate\":\"01/03/2026\",\"extra\":\"ignored\"}");

        assertEquals(9, fields.size());
        assertEquals("0000123", fields.get("contractNumber"));
        assertEquals("0012345678", fields.get("partyATaxId"));
        assertEquals("001.500.000", fields.get("value"));
        assertEquals("01/03/2026", fields.get("endDate"));
        assertFalse(fields.containsKey("extra"));
    }

    @Test void rejectsUnsupportedDocumentTypeBeforeReservingUsage() {
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        AiOcrService service = new AiOcrService(properties, gateway, usage, new ObjectMapper());

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.extract(List.of(), "PASSPORT", true, 10L, UUID.randomUUID()));
        assertTrue(error.getMessage().contains("chưa được hỗ trợ"));
        verifyNoInteractions(gateway, usage);
    }

    @Test void autoDocumentRequiresExactlyOneFileBeforeReservingUsage() {
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        AiOcrService service = new AiOcrService(properties, gateway, usage, new ObjectMapper());
        var files = List.<org.springframework.web.multipart.MultipartFile>of(
                new MockMultipartFile("files", "one.png", "image/png", new byte[]{1}),
                new MockMultipartFile("files", "two.png", "image/png", new byte[]{1}));

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.extract(files, AiOcrService.AUTO_DOCUMENT, true, 10L, UUID.randomUUID()));
        assertTrue(error.getMessage().contains("đúng 1 tệp"));
        verifyNoInteractions(gateway, usage);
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

    @Test void extractsContractWithDedicatedPromptAndWhitelistUsingMockGateway() throws Exception {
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
            String prompt = content.get(0).get("text").toString();
            assertTrue(prompt.contains("\"contractNumber\":\"\""));
            assertTrue(prompt.contains("\"partyATaxId\":\"\""));
            assertTrue(prompt.contains("Giữ nguyên số 0 ở đầu"));
            return new AiGatewayClient.Completion("{\"contractNumber\":\"000123\",\"partyATaxId\":\"0012345678\",\"value\":\"001.500\",\"extra\":\"ignored\"}", "mock-vision", 10, 3);
        });

        var result = new AiOcrService(properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "contract.png", "image/png", imageBytes)),
                AiOcrService.CONTRACT, true, 10L, UUID.randomUUID());

        assertEquals(AiOcrService.CONTRACT, result.documentType());
        assertEquals(9, result.fields().size());
        assertEquals("000123", result.fields().get("contractNumber"));
        assertEquals("0012345678", result.fields().get("partyATaxId"));
        assertEquals("001.500", result.fields().get("value"));
        assertFalse(result.fields().containsKey("extra"));
    }

    @Test void autoDocumentClassifiesAndWhitelistsFieldsFromDetectedType() throws Exception {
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
            String prompt = content.get(0).get("text").toString();
            assertTrue(prompt.contains("INVOICE, BUSINESS_LICENSE, IDENTITY_CARD, CONTRACT hoặc UNKNOWN"));
            assertTrue(prompt.contains("\"documentType\":\"...\",\"fields\":{...}"));
            return new AiGatewayClient.Completion(
                    "{\"documentType\":\"BUSINESS_LICENSE\",\"fields\":{\"mst\":\"0012345678\",\"companyName\":\"Công ty mẫu\",\"idNumber\":\"012345678901\",\"extra\":\"ignored\"}}",
                    "mock-vision", 10, 3);
        });

        var result = new AiOcrService(properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "document.png", "image/png", imageBytes)),
                AiOcrService.AUTO_DOCUMENT, true, 10L, UUID.randomUUID());

        assertEquals(AiOcrService.BUSINESS_LICENSE, result.documentType());
        assertEquals(7, result.fields().size());
        assertEquals("0012345678", result.fields().get("mst"));
        assertEquals("Công ty mẫu", result.fields().get("companyName"));
        assertFalse(result.fields().containsKey("idNumber"));
        assertFalse(result.fields().containsKey("extra"));
    }

    @Test void autoDocumentDoesNotReturnBusinessLicenseFieldsForIdentityCard() throws Exception {
        byte[] imageBytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", out);
            imageBytes = out.toByteArray();
        }
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        when(usage.reserve(anyLong(), any(), isNull(), eq("OCR")))
                .thenReturn(new AiUsageService.Reservation(UUID.randomUUID(), null, "RESERVED", false));
        when(gateway.completeContent(anyList(), any(), anyInt())).thenReturn(new AiGatewayClient.Completion(
                "{\"documentType\":\"IDENTITY_CARD\",\"fields\":{\"idNumber\":\"001234567890\",\"mst\":\"0098765432\"}}",
                "mock-vision", 10, 3));

        var result = new AiOcrService(properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "document.png", "image/png", imageBytes)),
                AiOcrService.AUTO_DOCUMENT, true, 10L, UUID.randomUUID());

        assertEquals(AiOcrService.IDENTITY_CARD, result.documentType());
        assertEquals("001234567890", result.fields().get("idNumber"));
        assertFalse(result.fields().containsKey("mst"));
        assertFalse(result.fields().containsKey("companyName"));
    }

    @Test void autoDocumentRejectsUnknownResultWithManualSelectionMessage() throws Exception {
        byte[] imageBytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", out);
            imageBytes = out.toByteArray();
        }
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        when(usage.reserve(anyLong(), any(), isNull(), eq("OCR")))
                .thenReturn(new AiUsageService.Reservation(UUID.randomUUID(), null, "RESERVED", false));
        when(gateway.completeContent(anyList(), any(), anyInt())).thenReturn(
                new AiGatewayClient.Completion("{\"documentType\":\"UNKNOWN\",\"fields\":{}}", "mock-vision", 10, 3));

        BusinessException error = assertThrows(BusinessException.class, () -> new AiOcrService(
                properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "document.png", "image/png", imageBytes)),
                AiOcrService.AUTO_DOCUMENT, true, 10L, UUID.randomUUID()));

        assertTrue(error.getMessage().contains("chọn loại giấy tờ thủ công"));
        verify(usage).finish(anyLong(), any(), eq("FAILED"), isNull(), eq(0L), eq(0L), eq("EXTERNAL_ERROR"));
    }

    @Test void autoDocumentRejectsMalformedResultWithManualSelectionMessage() throws Exception {
        byte[] imageBytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", out);
            imageBytes = out.toByteArray();
        }
        AiProperties properties = new AiProperties();
        AiGatewayClient gateway = mock(AiGatewayClient.class);
        AiUsageService usage = mock(AiUsageService.class);
        when(usage.reserve(anyLong(), any(), isNull(), eq("OCR")))
                .thenReturn(new AiUsageService.Reservation(UUID.randomUUID(), null, "RESERVED", false));
        when(gateway.completeContent(anyList(), any(), anyInt())).thenReturn(
                new AiGatewayClient.Completion("{\"documentType\":\"CONTRACT\",\"fields\":[]}", "mock-vision", 10, 3));

        BusinessException error = assertThrows(BusinessException.class, () -> new AiOcrService(
                properties, gateway, usage, new ObjectMapper()).extract(
                List.of(new MockMultipartFile("files", "document.png", "image/png", imageBytes)),
                AiOcrService.AUTO_DOCUMENT, true, 10L, UUID.randomUUID()));

        assertTrue(error.getMessage().contains("chọn loại giấy tờ thủ công"));
        verify(usage).finish(anyLong(), any(), eq("FAILED"), isNull(), eq(0L), eq(0L), eq("EXTERNAL_ERROR"));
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
