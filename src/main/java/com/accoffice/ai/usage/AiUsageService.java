package com.accoffice.ai.usage;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

@Service
public class AiUsageService {
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcClient db;
    private final AiQuotaPolicyService quotaPolicy;
    private final AiProperties properties;

    public record Reservation(UUID requestId, UUID messageId, String status, boolean duplicate) {}
    public record Usage(String day, long chatUsed, long chatReserved, Long chatLimit,
                        long ocrUsed, long ocrReserved, Long ocrLimit, boolean enabled, String resetAt,
                        long chatTokensUsed, long chatTokensReserved, Long chatTokensLimit,
                        boolean tokenReconciliationPending) {}

    public AiUsageService(JdbcClient db, AiQuotaPolicyService quotaPolicy, AiProperties properties) { this.db=db; this.quotaPolicy=quotaPolicy; this.properties=properties; }

    @Transactional
    public Reservation reserve(long userId, UUID requestId, UUID messageId, String action) {
        if (!"CHAT".equals(action) && !"OCR".equals(action))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Loại hạn mức AI không hợp lệ.");
        db.sql("SELECT id FROM users WHERE id=? FOR UPDATE").param(userId).query(Long.class).single();
        var existing=db.sql("SELECT message_id,status FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                .param(userId).param(requestId)
                .query((rs,n)->new Reservation(requestId,rs.getObject("message_id",UUID.class),rs.getString("status"),true))
                .optional();
        if(existing.isPresent())return existing.get();

        LocalDate day=LocalDate.now(VIETNAM);
        db.sql("INSERT INTO ai_usage_counters(user_id,usage_day) VALUES (?,?) ON CONFLICT DO NOTHING").param(userId).param(day).update();
        CounterRow counter=counter(userId,day,true);
        AiQuotaPolicyService.Effective q=quotaPolicy.effective(userId);
        if(!q.enabled())throw new BusinessException(ErrorCode.AI_DISABLED,"Tính năng AI đang bị tắt cho tài khoản này.");
        boolean chat="CHAT".equals(action); long limit=chat?q.effectiveChatLimit():q.effectiveOcrLimit();
        long used=chat?counter.chatUsed():counter.ocrUsed(), reserved=chat?counter.chatReserved():counter.ocrReserved();
        if(used+reserved>=limit)throw new BusinessException(chat?ErrorCode.CHAT_LIMIT_REACHED:ErrorCode.OCR_LIMIT_REACHED,"Đã dùng hết hạn mức AI hôm nay. Hạn mức sẽ được làm mới lúc 00:00 giờ Việt Nam.");
        int inserted=db.sql("INSERT INTO ai_usage_logs(user_id,request_id,message_id,action,status,usage_day) VALUES (?,?,?,?,'RESERVED',?) ON CONFLICT(user_id,request_id) DO NOTHING")
                .param(userId).param(requestId).param(messageId).param(action).param(day).update();
        if(inserted==0) {
            return db.sql("SELECT message_id,status FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                    .param(userId).param(requestId)
                    .query((rs,n)->new Reservation(requestId,rs.getObject("message_id",UUID.class),rs.getString("status"),true)).single();
        }
        String col=chat?"chat_reserved":"ocr_reserved";
        db.sql("UPDATE ai_usage_counters SET "+col+"="+col+"+1 WHERE user_id=? AND usage_day=?").param(userId).param(day).update();
        return new Reservation(requestId,messageId,"RESERVED",false);
    }

    @Transactional
    public AiCallBudget.Reservation reserveModelCall(long userId, UUID requestId, long estimatedInputTokens, long maxOutputTokens) {
        LocalDate day=db.sql("SELECT usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=? AND status='RESERVED' FOR UPDATE")
                .param(userId).param(requestId).query(LocalDate.class).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT,"Không thể giữ token cho yêu cầu AI đã kết thúc."));
        if(estimatedInputTokens<0||maxOutputTokens<0)
            throw new BusinessException(ErrorCode.INVALID_INPUT,"Dự phòng token AI không hợp lệ.");
        long amount;
        try { amount=Math.max(1,Math.addExact(estimatedInputTokens,maxOutputTokens)); }
        catch(ArithmeticException ex) { throw new BusinessException(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,"Không đủ ngân sách token chat hôm nay."); }
        CounterRow c=counter(userId,day,true); Long limit=quotaPolicy.effective(userId).effectiveTokenLimit();
        long committed;
        try { committed=Math.addExact(c.chatTokensUsed(),c.chatTokensReserved()); }
        catch(ArithmeticException ex) { committed=Long.MAX_VALUE; }
        if(limit!=null&&(committed>limit||amount>limit-committed))
            throw new BusinessException(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,"Đã dùng hết ngân sách token chat hôm nay.");
        UUID reservationId=UUID.randomUUID();
        db.sql("INSERT INTO ai_token_reservations(id,user_id,request_id,usage_day,reserved_tokens,status) VALUES (?,?,?,?,?,'RESERVED')")
                .params(reservationId,userId,requestId,day,amount).update();
        db.sql("UPDATE ai_usage_counters SET chat_tokens_reserved=chat_tokens_reserved+? WHERE user_id=? AND usage_day=?")
                .params(amount,userId,day).update();
        db.sql("UPDATE ai_usage_logs SET token_reserved=token_reserved+? WHERE user_id=? AND request_id=? AND status='RESERVED'")
                .params(amount,userId,requestId).update();
        return new AiCallBudget.Reservation(reservationId,amount,day);
    }

    @Transactional
    public void reconcileModelCall(long userId,UUID requestId,AiCallBudget.Reservation reservation,
                                   long prompt,long completion,boolean known) {
        db.sql("SELECT id FROM ai_usage_logs WHERE user_id=? AND request_id=? FOR UPDATE")
                .params(userId,requestId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalStateException("AI usage request is missing."));
        TokenCall call=db.sql("SELECT usage_day,reserved_tokens,status FROM ai_token_reservations WHERE id=? AND user_id=? AND request_id=? FOR UPDATE")
                .params(reservation.id(),userId,requestId)
                .query((rs,n)->new TokenCall(rs.getObject("usage_day",LocalDate.class),rs.getLong("reserved_tokens"),rs.getString("status")))
                .optional().orElseThrow(() -> new IllegalStateException("Token reservation is missing."));
        if("RECONCILED".equals(call.status()))return;
        if(!known) {
            db.sql("UPDATE ai_token_reservations SET status='PENDING' WHERE id=? AND status='RESERVED'")
                    .params(reservation.id()).update();
            db.sql("UPDATE ai_usage_logs SET token_reconciliation_pending=TRUE WHERE user_id=? AND request_id=?")
                    .params(userId,requestId).update();
            return;
        }
        long safePrompt=Math.max(0,prompt), safeCompletion=Math.max(0,completion);
        long actual;
        try { actual=Math.addExact(safePrompt,safeCompletion); }
        catch(ArithmeticException ex) { actual=Long.MAX_VALUE; }
        CounterRow c=counter(userId,call.day(),true);
        if(c.chatTokensReserved()<call.reserved())
            throw new IllegalStateException("Reserved token counter is lower than its ledger.");
        int reconciled=db.sql("UPDATE ai_token_reservations SET prompt_tokens=?,completion_tokens=?,status='RECONCILED',reconciled_at=now() WHERE id=? AND status IN ('RESERVED','PENDING')")
                .params(safePrompt,safeCompletion,reservation.id()).update();
        if(reconciled==0)return;
        db.sql("UPDATE ai_usage_counters SET chat_tokens_reserved=chat_tokens_reserved-?,chat_tokens_used=chat_tokens_used+? WHERE user_id=? AND usage_day=?")
                .params(call.reserved(),actual,userId,call.day()).update();
        long overage=Math.max(0,actual-call.reserved());
        db.sql("""
                UPDATE ai_usage_logs l SET token_reserved=token_reserved-?,prompt_tokens=prompt_tokens+?,
                    completion_tokens=completion_tokens+?,token_overage=token_overage+?,
                    token_reconciliation_pending=EXISTS(SELECT 1 FROM ai_token_reservations r
                        WHERE r.user_id=l.user_id AND r.request_id=l.request_id AND r.status IN ('RESERVED','PENDING'))
                WHERE user_id=? AND request_id=? AND token_reserved>=?
                """).params(call.reserved(),safePrompt,safeCompletion,overage,userId,requestId,call.reserved()).update();
        if(overage>0) {
            db.sql("INSERT INTO activity_log(user_id,action,detail) VALUES (?,?,?)")
                    .params(userId,"AI_TOKEN_RESERVATION_EXCEEDED",
                            "requestId="+requestId+";reserved="+call.reserved()+";actual="+actual+";overage="+overage).update();
        }
    }

    public AiCallBudget callBudget(long userId,UUID requestId) {
        return new AiCallBudget() {
            @Override
            public Reservation reserve(long estimatedInputTokens,long maxOutputTokens) {
                return reserveModelCall(userId,requestId,estimatedInputTokens,maxOutputTokens);
            }
            @Override
            public void reconcile(Reservation reservation,long promptTokens,long completionTokens,boolean usageKnown) {
                reconcileModelCall(userId,requestId,reservation,promptTokens,completionTokens,usageKnown);
            }
        };
    }

    @Transactional
    public void finish(long userId,UUID requestId,String result,String model,long prompt,long completion,String errorCode) {
        finish(userId,requestId,result,model,prompt,completion,errorCode,false);
    }

    @Transactional
    public void finish(long userId,UUID requestId,String result,String model,long prompt,long completion,
                       String errorCode,boolean contentDelivered) {
        var reservation=db.sql("SELECT action,status,usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=? FOR UPDATE").param(userId).param(requestId)
                .query((rs,n)->new FinishRow(rs.getString("action"),rs.getString("status"),rs.getObject("usage_day",LocalDate.class))).optional().orElse(null);
        if(reservation==null||!"RESERVED".equals(reservation.status()))return;
        boolean chat="CHAT".equals(reservation.action()); String reserved=chat?"chat_reserved":"ocr_reserved", used=chat?"chat_used":"ocr_used";
        boolean billable="SUCCEEDED".equals(result)||("STOPPED".equals(result)&&contentDelivered);
        db.sql("UPDATE ai_usage_counters SET "+reserved+"=GREATEST(0,"+reserved+"-1),"+used+"="+used+"+? WHERE user_id=? AND usage_day=?").param(billable?1:0).param(userId).param(reservation.day()).update();
        db.sql("UPDATE ai_usage_logs SET status=?,model=?,prompt_tokens=GREATEST(prompt_tokens,?),completion_tokens=GREATEST(completion_tokens,?),error_code=?,token_reconciliation_pending=EXISTS(SELECT 1 FROM ai_token_reservations r WHERE r.user_id=ai_usage_logs.user_id AND r.request_id=ai_usage_logs.request_id AND r.status IN ('RESERVED','PENDING')),completed_at=now() WHERE user_id=? AND request_id=? AND status='RESERVED'")
                .params(result,safeModel(model),Math.max(0,prompt),Math.max(0,completion),safeError(errorCode),userId,requestId).update();
    }

    public Usage usage(long userId) {
        LocalDate day=LocalDate.now(VIETNAM); CounterRow c=counter(userId,day,false); AiQuotaPolicyService.Effective q=quotaPolicy.effective(userId);
        boolean pending=db.sql("SELECT EXISTS(SELECT 1 FROM ai_token_reservations WHERE user_id=? AND usage_day=? AND status IN ('RESERVED','PENDING'))")
                .params(userId,day).query(Boolean.class).single();
        return new Usage(day.toString(),c.chatUsed(),c.chatReserved(),q.effectiveChatLimit(),c.ocrUsed(),c.ocrReserved(),q.effectiveOcrLimit(),q.enabled(),day.plusDays(1).atStartOfDay(VIETNAM).toOffsetDateTime().toString(),c.chatTokensUsed(),c.chatTokensReserved(),q.effectiveTokenLimit(),pending);
    }

    @Scheduled(fixedDelayString="${app.ai.reservation-recovery-ms:60000}") @Transactional
    public void recoverAbandonedReservations() {
        db.sql("""
                WITH stale AS (
                    UPDATE ai_usage_logs
                    SET status='FAILED',error_code='INTERRUPTED',completed_at=now(),
                        token_reconciliation_pending=(token_reserved>0)
                    WHERE status='RESERVED' AND created_at<now()-(? * interval '1 second')
                    RETURNING user_id,usage_day,action
                ), grouped AS (
                    SELECT user_id,usage_day,count(*) FILTER(WHERE action='CHAT') chat_count,
                           count(*) FILTER(WHERE action='OCR') ocr_count
                    FROM stale GROUP BY user_id,usage_day
                )
                UPDATE ai_usage_counters c
                SET chat_reserved=GREATEST(0,c.chat_reserved-g.chat_count),
                    ocr_reserved=GREATEST(0,c.ocr_reserved-g.ocr_count)
                FROM grouped g WHERE c.user_id=g.user_id AND c.usage_day=g.usage_day
                """).param(properties.getRequestTimeoutSeconds()+120).update();
        db.sql("""
                UPDATE ai_token_reservations r SET status='PENDING'
                FROM ai_usage_logs l
                WHERE l.user_id=r.user_id AND l.request_id=r.request_id
                  AND l.status<>'RESERVED' AND r.status='RESERVED'
                """).update();
    }

    private CounterRow counter(long userId,LocalDate day,boolean lock) {
        String suffix=lock?" FOR UPDATE":"";
        return db.sql("SELECT chat_used,chat_reserved,ocr_used,ocr_reserved,chat_tokens_used,chat_tokens_reserved FROM ai_usage_counters WHERE user_id=? AND usage_day=?"+suffix)
                .params(userId,day).query((rs,n)->new CounterRow(rs.getLong("chat_used"),rs.getLong("chat_reserved"),
                        rs.getLong("ocr_used"),rs.getLong("ocr_reserved"),rs.getLong("chat_tokens_used"),
                        rs.getLong("chat_tokens_reserved"))).optional().orElse(new CounterRow(0,0,0,0,0,0));
    }
    private record FinishRow(String action,String status,LocalDate day){}
    private record TokenCall(LocalDate day,long reserved,String status){}
    private record CounterRow(long chatUsed,long chatReserved,long ocrUsed,long ocrReserved,long chatTokensUsed,long chatTokensReserved){}
    private static String safeModel(String v){if(v==null)return null;String x=v.replaceAll("[^a-zA-Z0-9._:/-]","");return x.substring(0,Math.min(200,x.length()));}
    private static String safeError(String v){if(v==null)return null;String x=v.replaceAll("[^A-Z0-9_-]","");return x.substring(0,Math.min(40,x.length()));}
}
