package com.accoffice.ai.ocr;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.gateway.AiGatewayException;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class AiOcrService {
    public static final String BUSINESS_LICENSE = "BUSINESS_LICENSE";
    public static final String IDENTITY_CARD = "IDENTITY_CARD";
    public static final String INVOICE = "INVOICE";
    public static final String CONTRACT = "CONTRACT";
    public static final String AUTO_DOCUMENT = "AUTO_DOCUMENT";
    private static final List<String> INVOICE_FIELDS = List.of(
            "invoiceNumber", "invoiceSeries", "invoiceDate", "sellerName", "sellerTaxId",
            "buyerName", "buyerTaxId", "subtotal", "vatAmount", "totalAmount");
    private static final List<String> BUSINESS_LICENSE_FIELDS = List.of(
            "mst", "companyName", "address", "representative", "position", "phone", "email");
    private static final List<String> IDENTITY_CARD_FIELDS = List.of(
            "idNumber", "issueDate", "issuePlace", "dateOfBirth", "permanentAddress");
    private static final List<String> CONTRACT_FIELDS = List.of(
            "contractNumber", "contractDate", "partyA", "partyATaxId", "partyB", "partyBTaxId",
            "value", "startDate", "endDate");
    private static final String AUTO_DOCUMENT_ERROR =
            "Không xác định được loại giấy tờ hoặc dữ liệu OCR không hợp lệ. Vui lòng chọn loại giấy tờ thủ công và thử lại.";
    private static final long MAX_PIXELS_PER_PAGE = 20_000_000L;
    private final AiProperties properties;
    private final AiGatewayClient gateway;
    private final AiUsageService usage;
    private final ObjectMapper mapper;

    public record OcrResult(String documentType, Map<String, String> fields, String model,
                            long promptTokens, long completionTokens) {}
    private record ParsedAutoDocument(String documentType, Map<String, String> fields) {}
    private record ImageData(String mime, byte[] bytes) {}

    public AiOcrService(AiProperties properties, AiGatewayClient gateway, AiUsageService usage, ObjectMapper mapper) {
        this.properties = properties;
        this.gateway = gateway;
        this.usage = usage;
        this.mapper = mapper;
    }

    public OcrResult extract(List<MultipartFile> files, String documentType, boolean consent,
                             long userId, UUID requestId) throws IOException {
        if (!properties.isOcrEnabled()) throw new BusinessException(ErrorCode.FORBIDDEN, "OCR đang được tắt trong cấu hình hệ thống.");
        if (!consent) throw new BusinessException(ErrorCode.INVALID_INPUT, "Bạn cần xác nhận đồng ý gửi tài liệu đến dịch vụ AI bên ngoài.");
        if (!BUSINESS_LICENSE.equals(documentType) && !IDENTITY_CARD.equals(documentType) && !INVOICE.equals(documentType)
                && !CONTRACT.equals(documentType) && !AUTO_DOCUMENT.equals(documentType))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Loại giấy tờ chưa được hỗ trợ.");
        if ((INVOICE.equals(documentType) || CONTRACT.equals(documentType) || AUTO_DOCUMENT.equals(documentType))
                && (files == null || files.size() != 1))
            throw new BusinessException(ErrorCode.INVALID_INPUT, INVOICE.equals(documentType)
                    ? "Hóa đơn cần đúng 1 tệp trong một lần phân tích."
                    : "Loại giấy tờ này cần đúng 1 tệp trong một lần phân tích.");
        if (files == null || files.isEmpty() || files.size() > 10)
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn từ 1 đến 10 tệp trong một lần phân tích.");
        long maxBytes = properties.getMaxUploadSizeMb() * 1024L * 1024L;
        long totalBytes = 0;
        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) throw new BusinessException(ErrorCode.INVALID_INPUT, "Có tệp rỗng trong danh sách.");
            totalBytes += file.getSize();
            if (totalBytes > maxBytes) throw new BusinessException(ErrorCode.INVALID_INPUT, "Tổng dung lượng tệp vượt " + properties.getMaxUploadSizeMb() + " MB.");
        }

        var images = new ArrayList<ImageData>();
        long totalPixels = 0;
        for (MultipartFile file : files) {
            byte[] raw = file.getBytes();
            String mime = sniff(raw);
            String declared = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
            if (!declared.isBlank() && !declared.equals("application/octet-stream") && !declared.equals(mime))
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Định dạng thực tế không khớp loại tệp được khai báo.");
            if ("application/pdf".equals(mime)) {
                try (var pdf = Loader.loadPDF(raw)) {
                    int pages = pdf.getNumberOfPages();
                    if (pages < 1 || pages > properties.getMaxPdfPages())
                        throw new BusinessException(ErrorCode.INVALID_INPUT, "PDF cần có từ 1 đến " + properties.getMaxPdfPages() + " trang.");
                    if (images.size() + pages > properties.getMaxPdfPages())
                        throw new BusinessException(ErrorCode.INVALID_INPUT, "Tổng số trang/ảnh trong lượt vượt giới hạn cấu hình.");
                    var renderer = new PDFRenderer(pdf);
                    for (int i = 0; i < pages; i++) {
                        BufferedImage page = renderer.renderImageWithDPI(i, 144);
                        long pixels = (long) page.getWidth() * page.getHeight();
                        totalPixels += pixels;
                        if (pixels > MAX_PIXELS_PER_PAGE || totalPixels > MAX_PIXELS_PER_PAGE * 2)
                            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tổng độ phân giải tài liệu vượt giới hạn xử lý.");
                        var out = new ByteArrayOutputStream();
                        if (!ImageIO.write(page, "png", out)) throw new BusinessException(ErrorCode.INVALID_INPUT, "Không thể dựng trang PDF thành ảnh.");
                        images.add(new ImageData("image/png", out.toByteArray()));
                        page.flush();
                    }
                } catch (BusinessException ex) { throw ex; }
                catch (Exception ex) { throw new BusinessException(ErrorCode.INVALID_INPUT, "PDF lỗi hoặc có cấu trúc không hỗ trợ."); }
            } else {
                long pixels = validateImage(raw, mime);
                totalPixels += pixels;
                if (pixels > MAX_PIXELS_PER_PAGE || totalPixels > MAX_PIXELS_PER_PAGE * 3)
                    throw new BusinessException(ErrorCode.INVALID_INPUT, "Tổng độ phân giải ảnh vượt giới hạn xử lý.");
                images.add(new ImageData(mime, raw.clone()));
            }
            java.util.Arrays.fill(raw, (byte) 0);
        }

        var content = new ArrayList<Map<String, Object>>();
        content.add(Map.of("type", "text", "text", prompt(documentType)));
        for (ImageData image : images) {
            content.add(Map.of("type", "image_url", "image_url", Map.of("url",
                    "data:" + image.mime() + ";base64," + Base64.getEncoder().encodeToString(image.bytes()))));
            java.util.Arrays.fill(image.bytes(), (byte) 0);
        }

        AiUsageService.Reservation reservation = usage.reserve(userId, requestId, null, "OCR");
        if (reservation.duplicate()) throw new BusinessException(ErrorCode.CONFLICT, "Yêu cầu OCR này đã được tiếp nhận. Tạo lượt mới nếu bạn muốn phân tích lại.");
        try {
            // OCR has its own request quota; it never consumes chat-token budget.
            var result = gateway.completeContent(properties.ocrModels(), content, 3000);
            String detectedType = documentType;
            Map<String, String> fields;
            if (AUTO_DOCUMENT.equals(documentType)) {
                ParsedAutoDocument parsed = parseAutoDocument(result.text());
                detectedType = parsed.documentType();
                fields = parsed.fields();
            } else if (INVOICE.equals(documentType)) {
                fields = parseInvoice(result.text());
            } else if (CONTRACT.equals(documentType)) {
                fields = parseContract(result.text());
            } else {
                fields = parse(result.text());
            }
            usage.finish(userId, requestId, "SUCCEEDED", result.model(), result.promptTokens(), result.completionTokens(), null);
            return new OcrResult(detectedType, fields, result.model(), result.promptTokens(), result.completionTokens());
        } catch (RuntimeException ex) {
            usage.finish(userId, requestId, "FAILED", null, 0, 0, errorCode(ex));
            if (ex instanceof BusinessException business) throw business;
            if (ex instanceof AiGatewayException gatewayError)
                throw new BusinessException(gatewayError.getKind() == AiGatewayException.Kind.RATE_LIMIT || gatewayError.getKind() == AiGatewayException.Kind.QUOTA
                        ? ErrorCode.TOO_MANY_REQUESTS : ErrorCode.EXTERNAL_ERROR, gatewayError.getMessage());
            throw ex;
        }
    }

    public static Map<String, String> parse(String raw) {
        return parseFields(raw, List.of("mst", "companyName", "address", "representative", "position",
                "idNumber", "issueDate", "issuePlace", "phone", "email", "dateOfBirth", "permanentAddress"));
    }

    public static Map<String, String> parseInvoice(String raw) {
        return parseFields(raw, INVOICE_FIELDS);
    }

    public static Map<String, String> parseContract(String raw) {
        return parseFields(raw, CONTRACT_FIELDS);
    }

    private static ParsedAutoDocument parseAutoDocument(String raw) {
        try {
            String text = raw == null ? "" : raw.strip();
            if (text.startsWith("```")) text = text.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").strip();
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end < start) throw new IllegalArgumentException();
            JsonNode root = new ObjectMapper().readTree(text.substring(start, end + 1));
            if (!root.isObject() || !root.path("documentType").isTextual() || !root.path("fields").isObject())
                throw new IllegalArgumentException();
            String type = root.path("documentType").asText();
            List<String> keys = switch (type) {
                case INVOICE -> INVOICE_FIELDS;
                case BUSINESS_LICENSE -> BUSINESS_LICENSE_FIELDS;
                case IDENTITY_CARD -> IDENTITY_CARD_FIELDS;
                case CONTRACT -> CONTRACT_FIELDS;
                default -> throw new IllegalArgumentException();
            };
            JsonNode fieldsNode = root.path("fields");
            for (var field = fieldsNode.fields(); field.hasNext();) {
                Map.Entry<String, JsonNode> entry = field.next();
                if (keys.contains(entry.getKey()) && !entry.getValue().isTextual())
                    throw new IllegalArgumentException();
            }
            var allowedFields = new LinkedHashMap<String, String>();
            for (String key : keys) {
                JsonNode value = fieldsNode.path(key);
                allowedFields.put(key, value.isTextual() ? value.asText() : "");
            }
            return new ParsedAutoDocument(type, sanitizeFields(allowedFields));
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, AUTO_DOCUMENT_ERROR);
        }
    }

    private static Map<String, String> parseFields(String raw, List<String> keys) {
        try {
            String text = raw == null ? "" : raw.strip();
            if (text.startsWith("```")) text = text.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").strip();
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end < start) throw new IllegalArgumentException();
            JsonNode root = new ObjectMapper().readTree(text.substring(start, end + 1));
            if (!root.isObject()) throw new IllegalArgumentException();
            var out = new LinkedHashMap<String, String>();
            for (String key : keys) {
                JsonNode node = root.path(key);
                String value = node.isValueNode() && node.isTextual() ? node.asText() : "";
                out.put(key, value);
            }
            return sanitizeFields(out);
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "AI OCR trả cấu trúc dữ liệu không hợp lệ. Hãy thử lại hoặc nhập tay.");
        }
    }

    private static Map<String, String> sanitizeFields(Map<String, String> fields) {
        var out = new LinkedHashMap<String, String>();
        fields.forEach((key, value) -> {
            String sanitized = Normalizer.normalize(value, Normalizer.Form.NFC)
                    .replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
            out.put(key, sanitized.substring(0, Math.min(2000, sanitized.length())));
        });
        return out;
    }

    private static long validateImage(byte[] bytes, String mime) {
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (stream == null) throw new IOException();
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException();
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                long pixels = (long) width * height;
                if (width < 1 || height < 1 || pixels > MAX_PIXELS_PER_PAGE) throw new BusinessException(ErrorCode.INVALID_INPUT, "Ảnh vượt giới hạn độ phân giải 20 megapixel.");
                return pixels;
            } finally { reader.dispose(); }
        } catch (BusinessException ex) { throw ex; }
        catch (Exception ex) { throw new BusinessException(ErrorCode.INVALID_INPUT, "Không đọc được nội dung ảnh " + mime + "."); }
    }

    private static String sniff(byte[] b) {
        if (b.length >= 8 && b[0] == (byte)0x89 && b[1] == 0x50 && b[2] == 0x4e && b[3] == 0x47) return "image/png";
        if (b.length >= 3 && b[0] == (byte)0xff && b[1] == (byte)0xd8 && b[2] == (byte)0xff) return "image/jpeg";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if (b.length >= 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') return "application/pdf";
        throw new BusinessException(ErrorCode.INVALID_INPUT, "Tệp không thuộc PNG, JPG, WebP hoặc PDF hợp lệ.");
    }
    private static String prompt(String type) {
        if (AUTO_DOCUMENT.equals(type)) {
            return "Đọc tài liệu và phân loại thành đúng một trong các loại: INVOICE, BUSINESS_LICENSE, IDENTITY_CARD, CONTRACT hoặc UNKNOWN. "
                    + "Trong cùng một lần, trích xuất các trường nhìn thấy rõ; chỉ sao chép chính xác, không đoán, không suy luận hoặc tính toán. "
                    + "Giữ nguyên số 0 ở đầu; trường không có hoặc không đọc chắc chắn để chuỗi rỗng. "
                    + "Trả duy nhất JSON theo cấu trúc {\"documentType\":\"...\",\"fields\":{...}} với mọi giá trị trường là chuỗi. "
                    + "fields chỉ chứa khóa thuộc loại đã phân loại: INVOICE [invoiceNumber, invoiceSeries, invoiceDate, sellerName, sellerTaxId, buyerName, buyerTaxId, subtotal, vatAmount, totalAmount]; "
                    + "BUSINESS_LICENSE [mst, companyName, address, representative, position, phone, email]; "
                    + "IDENTITY_CARD [idNumber, issueDate, issuePlace, dateOfBirth, permanentAddress]; "
                    + "CONTRACT [contractNumber, contractDate, partyA, partyATaxId, partyB, partyBTaxId, value, startDate, endDate]. "
                    + "Nếu không xác định được, dùng documentType UNKNOWN và fields là {}.";
        }
        if (INVOICE.equals(type)) {
            String shape = "{\"invoiceNumber\":\"\",\"invoiceSeries\":\"\",\"invoiceDate\":\"\",\"sellerName\":\"\",\"sellerTaxId\":\"\",\"buyerName\":\"\",\"buyerTaxId\":\"\",\"subtotal\":\"\",\"vatAmount\":\"\",\"totalAmount\":\"\"}";
            return "Trích xuất thông tin nhìn thấy trên hóa đơn. Chỉ sao chép chính xác nội dung đọc được; không suy luận hoặc tính toán. Giữ nguyên số 0 ở đầu và định dạng số tiền dưới dạng chuỗi. Trường không có hoặc không đọc chắc chắn phải để chuỗi rỗng. Trả JSON theo đúng các khóa và kiểu chuỗi sau, không thêm khóa: " + shape;
        }
        if (CONTRACT.equals(type)) {
            String shape = "{\"contractNumber\":\"\",\"contractDate\":\"\",\"partyA\":\"\",\"partyATaxId\":\"\",\"partyB\":\"\",\"partyBTaxId\":\"\",\"value\":\"\",\"startDate\":\"\",\"endDate\":\"\"}";
            return "Trích xuất thông tin nhìn thấy trên hợp đồng. Chỉ sao chép chính xác nội dung đọc được; không suy luận hoặc tính toán. Giữ nguyên số 0 ở đầu. Trường không có hoặc không đọc chắc chắn phải để chuỗi rỗng. Trả JSON theo đúng các khóa và kiểu chuỗi sau, không thêm khóa: " + shape;
        }
        String shape = "{\"mst\":\"\",\"companyName\":\"\",\"address\":\"\",\"representative\":\"\",\"position\":\"\",\"idNumber\":\"\",\"issueDate\":\"\",\"issuePlace\":\"\",\"phone\":\"\",\"email\":\"\",\"dateOfBirth\":\"\",\"permanentAddress\":\"\"}";
        return "Trích xuất từ " + (BUSINESS_LICENSE.equals(type) ? "giấy chứng nhận đăng ký doanh nghiệp" : "giấy tờ tùy thân") + ". Chỉ sao chép thông tin nhìn thấy rõ; trường không có hoặc không đọc chắc chắn phải để chuỗi rỗng. Không suy luận, không bổ sung dữ liệu từ kiến thức bên ngoài. Trả JSON theo đúng các khóa và kiểu chuỗi sau, không thêm khóa: " + shape;
    }
    private static String errorCode(Throwable ex) {
        if (ex instanceof AiGatewayException g) return g.getKind().name();
        if (ex instanceof BusinessException b) return b.getErrorCode().name();
        return "OCR_ERROR";
    }
}
