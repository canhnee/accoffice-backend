package com.accoffice.ai.controller;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.accoffice.ai.usage.AiQuotaPolicyService;
import com.accoffice.common.response.ApiResponse;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.accoffice.common.security.UserPrincipal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import com.fasterxml.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
public class AdminAiController {
    private final AiGatewayClient gateway;
    private final AiKnowledgeService knowledge;
    private final AiProperties properties;
    private final JdbcClient db;
    private final com.accoffice.ai.usage.AiQuotaPolicyService quotaPolicy;
    private final com.accoffice.ai.usage.AiUsageService usageService;

    public AdminAiController(AiGatewayClient gateway, AiKnowledgeService knowledge, AiProperties properties, JdbcClient db,
                             com.accoffice.ai.usage.AiQuotaPolicyService quotaPolicy, com.accoffice.ai.usage.AiUsageService usageService) {
        this.gateway=gateway; this.knowledge=knowledge; this.properties=properties; this.db=db; this.quotaPolicy=quotaPolicy; this.usageService=usageService;
    }

    public record Overview(AiGatewayClient.Health gateway, long requests, long succeeded,
                           long failed, long promptTokens, long completionTokens) {}
    public record QuotaUpdate(Long chatDailyLimit, Long ocrDailyLimit, Long chatDailyTokenLimit, Boolean enabled, String version) {}
    public record QuotaView(long userId, boolean enabled, Long chatDailyLimit, Long ocrDailyLimit, Long chatDailyTokenLimit,
                            Long effectiveChatDailyLimit, Long effectiveOcrDailyLimit, Long effectiveChatDailyTokenLimit,
                            java.util.Map<String, String> sources, String version, com.accoffice.ai.usage.AiUsageService.Usage usage) {}

    public record DefaultsView(long chatDailyLimit, long ocrDailyLimit, Long chatDailyTokenLimit, String version,
                               java.util.Map<String, String> sources) {}
    public record DefaultsPreview(Affected affected) {}
    public record Affected(long chatDailyLimit, long ocrDailyLimit, long chatDailyTokenLimit) {}
    public record UsageStat(long userId, String action, String status, String model, long requests,
                            long promptTokens, long completionTokens, LocalDate day) {}

    @GetMapping("/overview")
    public ApiResponse<Overview> overview() {
        Map<String, Object> usage = db.sql("SELECT COUNT(*) requests, COUNT(*) FILTER (WHERE status IN ('SUCCEEDED','STOPPED')) succeeded, COUNT(*) FILTER (WHERE status='FAILED') failed, COALESCE(SUM(prompt_tokens),0) prompt_tokens, COALESCE(SUM(completion_tokens),0) completion_tokens FROM ai_usage_logs")
                .query().singleRow();
        return ApiResponse.success(new Overview(gateway.health(), num(usage, "requests"), num(usage, "succeeded"),
                num(usage, "failed"), num(usage, "prompt_tokens"), num(usage, "completion_tokens")));
    }

    @GetMapping("/health")
    public ApiResponse<AiGatewayClient.Health> health() { return ApiResponse.success(gateway.health()); }

    @GetMapping("/usage")
    public ApiResponse<List<UsageStat>> usage(@RequestParam(required=false) Long userId,
            @RequestParam(required=false) LocalDate from, @RequestParam(required=false) LocalDate to) {
        if (from != null && to != null && (to.isBefore(from) || to.isAfter(from.plusDays(366))))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Khoảng ngày thống kê không hợp lệ (tối đa 366 ngày).");
        String dayExpr = "(created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date";
        StringBuilder sql=new StringBuilder("SELECT user_id,action,status,model,COUNT(*) requests,COALESCE(SUM(prompt_tokens),0) prompt_tokens,COALESCE(SUM(completion_tokens),0) completion_tokens," + dayExpr + " usage_day FROM ai_usage_logs WHERE 1=1");
        var params=new ArrayList<Object>();
        if(userId!=null){sql.append(" AND user_id=?");params.add(userId);}
        if(from!=null){sql.append(" AND created_at>=?");params.add(from.atStartOfDay(ZoneId.of("Asia/Ho_Chi_Minh")).toOffsetDateTime());}
        if(to!=null){sql.append(" AND created_at<?");params.add(to.plusDays(1).atStartOfDay(ZoneId.of("Asia/Ho_Chi_Minh")).toOffsetDateTime());}
        sql.append(" GROUP BY user_id,action,status,model,").append(dayExpr).append(" ORDER BY usage_day DESC,user_id LIMIT 500");
        var query=db.sql(sql.toString());for(Object parameter:params)query=query.param(parameter);
        return ApiResponse.success(query.query((r,n)->new UsageStat(r.getLong("user_id"),r.getString("action"),r.getString("status"),r.getString("model"),r.getLong("requests"),r.getLong("prompt_tokens"),r.getLong("completion_tokens"),r.getObject("usage_day",LocalDate.class))).list());
    }

    @GetMapping("/knowledge")
    public ApiResponse<List<AiKnowledgeService.SourceView>> knowledge() { return ApiResponse.success(knowledge.listSources()); }

    @PutMapping("/knowledge/{articleId}")
    public ApiResponse<AiKnowledgeService.SourceView> select(@PathVariable long articleId,
            @RequestParam boolean enabled, @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(knowledge.selectArticle(articleId, enabled, actor.id()));
    }

    @PutMapping("/knowledge/{sourceType}/{sourceRef}")
    public ApiResponse<AiKnowledgeService.SourceView> selectTyped(@PathVariable String sourceType,
            @PathVariable long sourceRef, @RequestParam boolean enabled, @AuthenticationPrincipal UserPrincipal actor) {
        return ApiResponse.success(knowledge.selectSource(sourceType, sourceRef, enabled, actor.id()));
    }

    @PostMapping("/knowledge/{articleId}/reindex")
    public ApiResponse<AiKnowledgeService.SourceView> reindex(@PathVariable long articleId) {
        return ApiResponse.success(knowledge.reindexArticle(articleId));
    }

    @PostMapping("/knowledge/{sourceType}/{sourceRef}/reindex")
    public ApiResponse<AiKnowledgeService.SourceView> reindexTyped(@PathVariable String sourceType,
            @PathVariable long sourceRef) {
        return ApiResponse.success(knowledge.reindexSource(sourceType, sourceRef));
    }

    @PutMapping("/quotas/{userId}")
    public ApiResponse<QuotaView> quota(@PathVariable long userId, @RequestBody JsonNode input,
                                   @org.springframework.security.core.annotation.AuthenticationPrincipal com.accoffice.common.security.UserPrincipal actor) {
        requireAccountQuota(input);
        var view=quotaPolicy.updateUser(userId, nullableInteger(input,"chatDailyLimit",100_000), nullableInteger(input,"ocrDailyLimit",10_000),
                input.has("chatDailyTokenLimit") ? nullableInteger(input,"chatDailyTokenLimit",AiQuotaPolicyService.MAX_SAFE_INTEGER) : null,
                boolValue(input,"enabled"), requiredVersion(input), true, true,
                input.has("chatDailyTokenLimit"), input.has("enabled"), actor.id());
        return ApiResponse.success(toView(userId, view));
    }

    @GetMapping("/quotas/{userId}")
    public ApiResponse<QuotaView> quota(@PathVariable long userId) {
        return ApiResponse.success(toView(userId, quotaPolicy.effective(userId)));
    }

    @GetMapping("/quotas/defaults")
    public ApiResponse<DefaultsView> defaults() {
        var p=quotaPolicy.policy();
        return ApiResponse.success(new DefaultsView(p.chatLimit(),p.ocrLimit(),p.tokenLimit(),Long.toString(p.version()),
                Map.of("chatDailyLimit",p.chatSource(),"ocrDailyLimit",p.ocrSource(),"chatDailyTokenLimit",p.tokenSource())));
    }

    @PostMapping("/quotas/defaults/preview")
    public ApiResponse<DefaultsPreview> preview(@RequestBody JsonNode input) {
        DefaultsRequest request=defaultsRequest(input);
        var c=quotaPolicy.preview(request.chat(),request.ocr(),request.token(),request.version());
        return ApiResponse.success(new DefaultsPreview(new Affected(c.chatAffected(),c.ocrAffected(),c.tokenAffected())));
    }

    @PutMapping("/quotas/defaults")
    public ApiResponse<DefaultsView> updateDefaults(@RequestBody JsonNode input,
            @AuthenticationPrincipal com.accoffice.common.security.UserPrincipal actor) {
        DefaultsRequest request=defaultsRequest(input);
        var p=quotaPolicy.updateDefaults(request.chat(),request.ocr(),request.token(),request.version(),actor.id());
        return ApiResponse.success(new DefaultsView(p.chatLimit(),p.ocrLimit(),p.tokenLimit(),Long.toString(p.version()),
                Map.of("chatDailyLimit",p.chatSource(),"ocrDailyLimit",p.ocrSource(),"chatDailyTokenLimit",p.tokenSource())));
    }

    private QuotaView toView(long userId, com.accoffice.ai.usage.AiQuotaPolicyService.Effective q) {
        return new QuotaView(userId,q.enabled(),q.chatLimit(),q.ocrLimit(),q.tokenLimit(),q.effectiveChatLimit(),q.effectiveOcrLimit(),q.effectiveTokenLimit(),q.sources(),q.version(),usageService.usage(userId));
    }
    private static DefaultsRequest defaultsRequest(JsonNode input) {
        requireObject(input);
        long chat=requiredInteger(input,"chatDailyLimit",100_000);
        long ocr=requiredInteger(input,"ocrDailyLimit",10_000);
        Long token=nullableInteger(input,"chatDailyTokenLimit",AiQuotaPolicyService.MAX_SAFE_INTEGER);
        return new DefaultsRequest(chat,ocr,token,requiredVersion(input));
    }
    private static void requireAccountQuota(JsonNode input) {
        requireObject(input);
        nullableInteger(input,"chatDailyLimit",100_000);
        nullableInteger(input,"ocrDailyLimit",10_000);
        if (!input.has("chatDailyLimit") || !input.has("ocrDailyLimit") || !input.has("enabled"))
            throw invalidInput("Cần chatDailyLimit, ocrDailyLimit và enabled.");
        if (input.has("chatDailyTokenLimit"))
            nullableInteger(input,"chatDailyTokenLimit",AiQuotaPolicyService.MAX_SAFE_INTEGER);
        boolValue(input,"enabled");
        requiredVersion(input);
    }
    private static void requireObject(JsonNode input) {
        if (input == null || !input.isObject()) throw invalidInput("Dữ liệu hạn mức AI không hợp lệ.");
    }
    private static long requiredInteger(JsonNode input,String name,long max) {
        if (!input.has(name) || input.get(name).isNull()) throw invalidInput(name+" là bắt buộc và phải là số nguyên.");
        return integerValue(input.get(name),name,max);
    }
    private static Long nullableInteger(JsonNode input,String name,long max) {
        if (!input.has(name)) throw invalidInput(name+" là bắt buộc.");
        JsonNode value=input.get(name);
        return value.isNull()?null:integerValue(value,name,max);
    }
    private static long integerValue(JsonNode value,String name,long max) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalidInput(name+" phải là số nguyên JSON hợp lệ.");
        long number=value.longValue();
        if (number<0 || number>max) throw invalidInput(name+" không nằm trong khoảng cho phép.");
        return number;
    }
    private static Boolean boolValue(JsonNode input,String name) {
        if (!input.has(name) || !input.get(name).isBoolean()) throw invalidInput(name+" phải là true hoặc false.");
        return input.get(name).booleanValue();
    }
    private static String requiredVersion(JsonNode input) {
        JsonNode version=input.get("version");
        if (version==null || !version.isTextual() || version.textValue().isBlank())
            throw invalidInput("version là bắt buộc.");
        return version.textValue();
    }
    private static BusinessException invalidInput(String message) {
        return new BusinessException(ErrorCode.INVALID_INPUT,message);
    }
    private record DefaultsRequest(long chat,long ocr,Long token,String version) {}

    private static long num(Map<String, Object> row, String key) { Object value = row.get(key); return value instanceof Number n ? n.longValue() : 0; }
    private static Long nullableNum(Object value) { return value instanceof Number n ? n.longValue() : null; }
}
