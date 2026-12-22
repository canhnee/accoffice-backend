package com.accoffice.ai.chat;

import com.accoffice.ai.chat.ChatRoute.Kind;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Read-only tools. Account and conversation identifiers never come from the model. */
public enum AgentTool {
    FEATURE_NAVIGATION("Tìm đường dẫn, vị trí menu, quyền truy cập hoặc kiểm tra chức năng đã triển khai trong AccOffice hay chưa. query là tên hoặc mô tả ngắn chức năng.", true),
    BUSINESS_FILTER("Lọc lại danh sách doanh nghiệp/MST vừa tra trong cùng cuộc trò chuyện theo địa chỉ, tỉnh/thành hoặc trạng thái.", false),
    PERSONAL_FILES("Đếm tệp của chính người hỏi theo ngày hoặc loại.", false),
    MY_USAGE("Kiểm tra hạn mức chat, OCR và token của người hỏi hôm nay.", false),
    KNOWLEDGE("Tìm quy trình, biểu mẫu, chính sách công ty, hướng dẫn xử lý. query là 2-6 từ khóa chủ đề tiếng Việt, không thêm số liệu.", true),
    BHXH("Tìm mã cơ quan BHXH theo địa bàn hoặc mã người dùng cung cấp.", false),
    VAT("Tính tiền VAT hoặc tách VAT cho một số tiền.", false),
    INVOICE_SAMPLES("Tìm mẫu hóa đơn, báo giá. query là tên nhà cung cấp được nêu hoặc chuỗi rỗng.", true),
    INVOICE_LOOKUP("Yêu cầu kiểm tra hóa đơn đã phát hành hoặc TK01.", false),
    CHAT("Kiến thức chung, giải thích khái niệm hoặc trò chuyện.", false);

    private final String description;
    private final boolean query;
    AgentTool(String description, boolean query) {
        this.description = description;
        this.query = query;
    }

    private String id() { return name().toLowerCase(Locale.ROOT); }

    public static List<Map<String,Object>> schemas() {
        return Arrays.stream(values()).map(t -> tool(t.id(), t.description, t.query)).toList();
    }

    private static Map<String,Object> tool(String name, String description, boolean query) {
        var params = new LinkedHashMap<String,Object>();
        params.put("type","object");
        params.put("additionalProperties", false);
        params.put("properties", query ? Map.of("query", Map.of("type","string","maxLength",160)) : Map.of());
        params.put("required", query ? List.of("query") : List.of());
        return Map.of("type","function","function", Map.of("name", name, "description", description, "parameters", params));
    }

    public record Selection(String name, String query) {}
    private static final Selection NONE = new Selection("", "");

    private static final List<String> READS = List.of("personal_files", "my_usage", "vat");

    public static Map<String,Object> planSchema(int count) {
        var steps = Map.of("type","array", "minItems",count, "maxItems",count,
                "items",Map.of("type","string", "enum",READS));
        return Map.of("type","function","function",Map.of("name","plan_reads",
                "description","Chọn đúng một công cụ cho mỗi dòng theo thứ tự. Không thêm đối số.",
                "parameters",Map.of("type","object","additionalProperties",false,
                        "properties",Map.of("steps",steps),"required",List.of("steps"))));
    }

    public static Selection decodePlan(JsonNode calls, ObjectMapper mapper, int count) {
        if (count < 2 || count > 3 || !calls.isArray() || calls.size()!=1
                || !"function".equals(calls.get(0).path("type").asText())) return NONE;
        var fn = calls.get(0).path("function");
        if (!"plan_reads".equals(fn.path("name").asText()) || !fn.path("arguments").isTextual()) return NONE;
        try {
            JsonNode args = mapper.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readValue(fn.get("arguments").textValue());
            if (!args.isObject() || args.size()!=1 || !args.path("steps").isArray() || args.get("steps").size()!=count)
                return NONE;
            var names = new java.util.ArrayList<String>();
            for (var step : args.get("steps")) {
                if (!step.isTextual() || !READS.contains(step.textValue())) return NONE;
                names.add(step.textValue());
            }
            return new Selection("plan_reads",String.join(",",names));
        } catch (IOException ignored) {
            return NONE;
        }
    }

    public static Selection decode(JsonNode calls, ObjectMapper mapper) {
        if (!calls.isArray() || calls.size()!=1 || !"function".equals(calls.get(0).path("type").asText())) return NONE;
        var fn = calls.get(0).path("function");
        var tool = find(fn.path("name").asText());
        if (tool == null || !fn.path("arguments").isTextual()) return NONE;
        try {
            JsonNode args = mapper.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readValue(fn.get("arguments").textValue());
            if (!args.isObject() || args.size() != (tool.query ? 1 : 0)) return NONE;
            if (!tool.query) return new Selection(tool.id(), "");
            var q = args.path("query");
            if (!q.isTextual() || q.textValue().length()>160 || q.textValue().chars().anyMatch(Character::isISOControl)) return NONE;
            return new Selection(tool.id(), q.textValue().strip());
        } catch (IOException ignored) {
            return NONE;
        }
    }

    static AgentTool find(String name) {
        return Arrays.stream(values()).filter(t -> t.id().equals(name)).findFirst().orElse(null);
    }

    static List<AiKnowledgeService.SearchResult> searchDocuments(AiKnowledgeService knowledge,
            long userId, String planned, String question, boolean auto, AtomicBoolean stopped) {
        String query = planned.isBlank() ? question : planned;
        var hits = knowledge.searchArticles(userId, query, 5).stream().filter(knowledge::isCurrent).toList();
        if (!hits.isEmpty() || !auto || stopped.get()
                || AiKnowledgeService.fold(query).equals(AiKnowledgeService.fold(question))) return hits;
        return knowledge.searchArticles(userId, question, 5).stream().filter(knowledge::isCurrent).toList();
    }

    ChatRoute route(String question, String query, String prior, ChatRoute fallback) {
        String q = AiKnowledgeService.fold(question);
        return switch (this) {
            case FEATURE_NAVIGATION -> new ChatRoute(Kind.FEATURE_NAVIGATION, query.isBlank() ? question : query);
            case BUSINESS_FILTER -> new ChatRoute(Kind.BUSINESS_FILTER, question);
            case PERSONAL_FILES -> ChatRoute.personalScope(q);
            case MY_USAGE -> ChatRoute.usageScope(question);
            case KNOWLEDGE -> new ChatRoute(Kind.DOCUMENTS, prior + (query.isBlank() ? question : query));
            case BHXH -> ChatRoute.of(Kind.BHXH);
            case VAT -> ChatRoute.of(Kind.VAT);
            case INVOICE_SAMPLES -> new ChatRoute(Kind.INVOICE_SAMPLES, query);
            case INVOICE_LOOKUP -> ChatRoute.of(Kind.INVOICE_LOOKUP);
            case CHAT -> fallback;
        };
    }
}
