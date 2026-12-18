package com.accoffice.document.service;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class DkkdOcrService {
    private static final int MAX_FILES = 3;
    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    private final ObjectMapper mapper;
    private final String geminiApiKey;
    private final String geminiModel;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public record DkkdData(
            String mst,
            String companyName,
            String address,
            String representative,
            String position,
            String idNumber,
            String issueDate,
            String issuePlace,
            String phone,
            String email
    ) {}

    public DkkdOcrService(
            ObjectMapper mapper,
            @Value("${app.ocr.gemini-api-key:}") String geminiApiKey,
            @Value("${app.ocr.gemini-model:gemini-2.5-flash}") String geminiModel
    ) {
        this.mapper = mapper;
        this.geminiApiKey = geminiApiKey == null ? "" : geminiApiKey.strip();
        this.geminiModel = (geminiModel == null || geminiModel.isBlank()) ? "gemini-2.5-flash" : geminiModel.strip();
    }

    public DkkdData extract(List<MultipartFile> files) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Vui lòng chọn ít nhất 1 ảnh hoặc tệp PDF Giấy ĐKKD.");
        }
        if (files.size() > MAX_FILES) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Tối đa " + MAX_FILES + " tệp mỗi lần phân tích.");
        }
        if (geminiApiKey.isBlank()) {
            throw new BusinessException(
                    ErrorCode.EXTERNAL_ERROR,
                    "Chưa cấu hình GEMINI_API_KEY trên máy chủ để phân tích Giấy ĐKKD bằng AI."
            );
        }

        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(Map.of("text", """
                Trích xuất thông tin từ Giấy chứng nhận đăng ký doanh nghiệp / Giấy tờ tùy thân đính kèm.
                Trả về DUY NHẤT JSON hợp lệ (không markdown) theo đúng các khóa sau, để chuỗi rỗng "" nếu không có:
                {
                  "mst": "",
                  "companyName": "",
                  "address": "",
                  "representative": "",
                  "position": "",
                  "idNumber": "",
                  "issueDate": "",
                  "issuePlace": "",
                  "phone": "",
                  "email": ""
                }
                """));

        for (MultipartFile file : files) {
            if (file == null || file.isEmpty()) continue;
            if (file.getSize() > MAX_FILE_BYTES) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "Mỗi tệp ĐKKD tối đa 10 MB.");
            }
            String mime = resolveMime(file);
            parts.add(Map.of(
                    "inline_data",
                    Map.of(
                            "mime_type", mime,
                            "data", Base64.getEncoder().encodeToString(file.getBytes())
                    )
            ));
        }

        String body = mapper.writeValueAsString(Map.of(
                "contents", List.of(Map.of("parts", parts)),
                "generationConfig", Map.of("responseMimeType", "application/json", "temperature", 0.1)
        ));

        URI endpoint = URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + geminiModel + ":generateContent?key=" + geminiApiKey);
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(45))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Dịch vụ AI OCR phản hồi lỗi (" + response.statusCode() + ").");
            }
            JsonNode root = mapper.readTree(response.body());
            String text = root.at("/candidates/0/content/parts/0/text").asText("");
            String cleaned = stripJsonFence(text);
            if (cleaned.isBlank()) {
                throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "AI OCR không trích xuất được nội dung từ tệp đã chọn.");
            }
            JsonNode data = mapper.readTree(cleaned);
            return new DkkdData(
                    data.path("mst").asText("").strip(),
                    data.path("companyName").asText("").strip(),
                    data.path("address").asText("").strip(),
                    data.path("representative").asText("").strip(),
                    data.path("position").asText("").strip(),
                    data.path("idNumber").asText("").strip(),
                    data.path("issueDate").asText("").strip(),
                    data.path("issuePlace").asText("").strip(),
                    data.path("phone").asText("").strip(),
                    data.path("email").asText("").strip()
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.EXTERNAL_ERROR, "Quá trình phân tích AI OCR bị gián đoạn.");
        }
    }

    private static String resolveMime(MultipartFile file) {
        String ct = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (ct.equals("application/pdf") || ct.equals("image/png") || ct.equals("image/jpeg") || ct.equals("image/webp")) {
            return ct;
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        throw new BusinessException(ErrorCode.INVALID_INPUT, "Chỉ hỗ trợ ảnh PNG, JPG, WebP hoặc tệp PDF.");
    }

    private static String stripJsonFence(String text) {
        String s = text == null ? "" : text.strip();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").strip();
        }
        return s;
    }
}
