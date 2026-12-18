package com.accoffice.ai.controller;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.rag.AiKnowledgeService;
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

@RestController
@RequestMapping("/api/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
public class AdminAiController {
    private final AiGatewayClient gateway;
    private final AiKnowledgeService knowledge;
    private final AiProperties properties;
    private final JdbcClient db;

    public AdminAiController(AiGatewayClient gateway, AiKnowledgeService knowledge, AiProperties properties, JdbcClient db) {
        this.gateway=gateway; this.knowledge=knowledge; this.properties=properties; this.db=db;
    }

    public record Overview(AiGatewayClient.Health gateway, long requests, long succeeded,
                           long failed, long promptTokens, long completionTokens) {}
    public record QuotaUpdate(Long chatDailyLimit, Long ocrDailyLimit, Boolean enabled) {}
    public record QuotaView(long userId, boolean enabled, Long chatDailyLimit, Long ocrDailyLimit,
                            long effectiveChatDailyLimit, long effectiveOcrDailyLimit) {}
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
    public ApiResponse<Void> quota(@PathVariable long userId, @RequestBody QuotaUpdate input,
                                   @org.springframework.security.core.annotation.AuthenticationPrincipal com.accoffice.common.security.UserPrincipal actor) {
        if (input.chatDailyLimit() != null && (input.chatDailyLimit() < 0 || input.chatDailyLimit() > 100_000)
                || input.ocrDailyLimit() != null && (input.ocrDailyLimit() < 0 || input.ocrDailyLimit() > 10_000))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Hạn mức phải nằm trong khoảng cho phép.");
        db.sql("INSERT INTO ai_user_quotas(user_id,chat_daily_limit,ocr_daily_limit,enabled,updated_by) VALUES (?,?,?,COALESCE(?,TRUE),?) ON CONFLICT(user_id) DO UPDATE SET chat_daily_limit=EXCLUDED.chat_daily_limit, ocr_daily_limit=EXCLUDED.ocr_daily_limit, enabled=COALESCE(?,ai_user_quotas.enabled), updated_by=?, updated_at=now()")
                .param(userId).param(input.chatDailyLimit()).param(input.ocrDailyLimit()).param(input.enabled()).param(actor.id())
                .param(input.enabled()).param(actor.id()).update();
        return ApiResponse.success(null);
    }

    @GetMapping("/quotas/{userId}")
    public ApiResponse<QuotaView> quota(@PathVariable long userId) {
        QuotaRow row=db.sql("SELECT enabled,chat_daily_limit,ocr_daily_limit FROM ai_user_quotas WHERE user_id=?")
                .param(userId).query((rs,n)->new QuotaRow(rs.getBoolean("enabled"),
                        rs.getObject("chat_daily_limit", Long.class),rs.getObject("ocr_daily_limit", Long.class)))
                .optional().orElse(null);
        Long chat=row==null?null:row.chatLimit(), ocr=row==null?null:row.ocrLimit();
        return ApiResponse.success(new QuotaView(userId,row==null||row.enabled(),chat,ocr,
                chat==null?properties.getDailyChatLimit():chat,ocr==null?properties.getDailyOcrLimit():ocr));
    }

    private record QuotaRow(boolean enabled, Long chatLimit, Long ocrLimit) {}
    private static long num(Map<String, Object> row, String key) { Object value = row.get(key); return value instanceof Number n ? n.longValue() : 0; }
    private static Long nullableNum(Object value) { return value instanceof Number n ? n.longValue() : null; }
}
