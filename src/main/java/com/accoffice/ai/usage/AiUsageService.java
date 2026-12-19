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
    public record TokenReservation(long amount, LocalDate day) {}
    public record Usage(String day, long chatUsed, long chatReserved, Long chatLimit,
                        long ocrUsed, long ocrReserved, Long ocrLimit, boolean enabled, String resetAt,
                        long chatTokensUsed, long chatTokensReserved, Long chatTokensLimit,
                        boolean tokenReconciliationPending) {}

    public AiUsageService(JdbcClient db, AiQuotaPolicyService quotaPolicy, AiProperties properties) { this.db=db; this.quotaPolicy=quotaPolicy; this.properties=properties; }

    @Transactional
    public Reservation reserve(long userId, UUID requestId, UUID messageId, String action) {
        LocalDate day=LocalDate.now(VIETNAM);
        db.sql("INSERT INTO ai_usage_counters(user_id,usage_day) VALUES (?,?) ON CONFLICT DO NOTHING").param(userId).param(day).update();
        CounterRow counter=counter(userId,day,true);
        var existing=db.sql("SELECT message_id,status FROM ai_usage_logs WHERE user_id=? AND request_id=?").param(userId).param(requestId)
                .query((rs,n)->new Reservation(requestId,rs.getObject("message_id",UUID.class),rs.getString("status"),true)).optional();
        if(existing.isPresent())return existing.get();
        AiQuotaPolicyService.Effective q=quotaPolicy.effective(userId);
        if(!q.enabled())throw new BusinessException(ErrorCode.AI_DISABLED,"Tính năng AI đang bị tắt cho tài khoản này.");
        boolean chat="CHAT".equals(action); long limit=chat?q.effectiveChatLimit():q.effectiveOcrLimit();
        long used=chat?counter.chatUsed():counter.ocrUsed(), reserved=chat?counter.chatReserved():counter.ocrReserved();
        if(used+reserved>=limit)throw new BusinessException(chat?ErrorCode.CHAT_LIMIT_REACHED:ErrorCode.OCR_LIMIT_REACHED,"Đã dùng hết hạn mức AI hôm nay. Hạn mức sẽ được làm mới lúc 00:00 giờ Việt Nam.");
        db.sql("INSERT INTO ai_usage_logs(user_id,request_id,message_id,action,status,usage_day) VALUES (?,?,?,?,'RESERVED',?)")
                .param(userId).param(requestId).param(messageId).param(action).param(day).update();
        String col=chat?"chat_reserved":"ocr_reserved";
        db.sql("UPDATE ai_usage_counters SET "+col+"="+col+"+1 WHERE user_id=? AND usage_day=?").param(userId).param(day).update();
        return new Reservation(requestId,messageId,"RESERVED",false);
    }

    @Transactional
    public TokenReservation reserveModelCall(long userId, UUID requestId, int inputCharacters, long maxOutputTokens) {
        LocalDate day=db.sql("SELECT usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=? AND status='RESERVED'").param(userId).param(requestId).query(LocalDate.class).optional().orElse(LocalDate.now(VIETNAM));
        long amount=Math.max(1,(inputCharacters+3L)/4L)+Math.max(0,maxOutputTokens);
        CounterRow c=counter(userId,day,true); Long limit=quotaPolicy.effective(userId).effectiveTokenLimit();
        if(limit!=null&&c.chatTokensUsed()+c.chatTokensReserved()+amount>limit)throw new BusinessException(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,"Đã dùng hết ngân sách token chat hôm nay.");
        db.sql("UPDATE ai_usage_counters SET chat_tokens_reserved=chat_tokens_reserved+? WHERE user_id=? AND usage_day=?").param(amount).param(userId).param(day).update();
        db.sql("UPDATE ai_usage_logs SET token_reserved=token_reserved+? WHERE user_id=? AND request_id=? AND status='RESERVED'").param(amount).param(userId).param(requestId).update();
        return new TokenReservation(amount, day);
    }

    @Transactional
    public void reconcileModelCall(long userId,UUID requestId,TokenReservation r,long prompt,long completion,boolean known) {
        if(!known){db.sql("UPDATE ai_usage_logs SET token_reconciliation_pending=TRUE WHERE user_id=? AND request_id=? AND status='RESERVED'").param(userId).param(requestId).update();return;}
        long actual=Math.max(0,prompt)+Math.max(0,completion); LocalDate day=r.day();
        db.sql("UPDATE ai_usage_counters SET chat_tokens_reserved=GREATEST(0,chat_tokens_reserved-?),chat_tokens_used=chat_tokens_used+? WHERE user_id=? AND usage_day=?").param(r.amount()).param(actual).param(userId).param(day).update();
        db.sql("UPDATE ai_usage_logs SET token_reserved=GREATEST(0,token_reserved-?),prompt_tokens=prompt_tokens+?,completion_tokens=completion_tokens+? WHERE user_id=? AND request_id=? AND status='RESERVED'").param(r.amount()).param(Math.max(0,prompt)).param(Math.max(0,completion)).param(userId).param(requestId).update();
    }

    @Transactional
    public void finish(long userId,UUID requestId,String result,String model,long prompt,long completion,String errorCode) {
        var reservation=db.sql("SELECT action,status,usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=? FOR UPDATE").param(userId).param(requestId)
                .query((rs,n)->new FinishRow(rs.getString("action"),rs.getString("status"),rs.getObject("usage_day",LocalDate.class))).optional().orElse(null);
        if(reservation==null||!"RESERVED".equals(reservation.status()))return;
        boolean chat="CHAT".equals(reservation.action()); String reserved=chat?"chat_reserved":"ocr_reserved", used=chat?"chat_used":"ocr_used";
        boolean billable="SUCCEEDED".equals(result)||("STOPPED".equals(result)&&completion>0);
        db.sql("UPDATE ai_usage_counters SET "+reserved+"=GREATEST(0,"+reserved+"-1),"+used+"="+used+"+? WHERE user_id=? AND usage_day=?").param(billable?1:0).param(userId).param(reservation.day()).update();
        db.sql("UPDATE ai_usage_logs SET status=?,model=?,prompt_tokens=GREATEST(prompt_tokens,?),completion_tokens=GREATEST(completion_tokens,?),error_code=?,token_reconciliation_pending=(token_reserved>0),completed_at=now() WHERE user_id=? AND request_id=? AND status='RESERVED'").param(result).param(safeModel(model)).param(Math.max(0,prompt)).param(Math.max(0,completion)).param(safeError(errorCode)).param(userId).param(requestId).update();
    }

    public Usage usage(long userId) {
        LocalDate day=LocalDate.now(VIETNAM); CounterRow c=counter(userId,day,false); AiQuotaPolicyService.Effective q=quotaPolicy.effective(userId);
        boolean pending=db.sql("SELECT EXISTS(SELECT 1 FROM ai_usage_logs WHERE user_id=? AND usage_day=? AND token_reconciliation_pending)").param(userId).param(day).query(Boolean.class).single();
        return new Usage(day.toString(),c.chatUsed(),c.chatReserved(),q.effectiveChatLimit(),c.ocrUsed(),c.ocrReserved(),q.effectiveOcrLimit(),q.enabled(),day.plusDays(1).atStartOfDay(VIETNAM).toOffsetDateTime().toString(),c.chatTokensUsed(),c.chatTokensReserved(),q.effectiveTokenLimit(),pending);
    }

    @Scheduled(fixedDelayString="${app.ai.reservation-recovery-ms:60000}") @Transactional
    public void recoverAbandonedReservations(){db.sql("""
      WITH stale AS (UPDATE ai_usage_logs SET status='FAILED',error_code='INTERRUPTED',completed_at=now() WHERE status='RESERVED' AND created_at<now()-(? * interval '1 second') RETURNING user_id,usage_day,action,token_reserved), grouped AS
      (SELECT user_id,usage_day,count(*) FILTER(WHERE action='CHAT') chat_count,count(*) FILTER(WHERE action='OCR') ocr_count,COALESCE(sum(token_reserved),0) token_count FROM stale GROUP BY user_id,usage_day)
      UPDATE ai_usage_counters c SET chat_reserved=GREATEST(0,c.chat_reserved-g.chat_count),ocr_reserved=GREATEST(0,c.ocr_reserved-g.ocr_count),chat_tokens_reserved=GREATEST(0,c.chat_tokens_reserved-g.token_count) FROM grouped g WHERE c.user_id=g.user_id AND c.usage_day=g.usage_day
      """).param(properties.getRequestTimeoutSeconds()+120).update();
        db.sql("""
          WITH candidates AS (SELECT id,user_id,usage_day,token_reserved FROM ai_usage_logs
            WHERE token_reconciliation_pending AND completed_at<now()-(? * interval '1 second')),
          stale AS (UPDATE ai_usage_logs l SET token_reconciliation_pending=FALSE,token_reserved=0
            FROM candidates c WHERE l.id=c.id RETURNING c.user_id,c.usage_day,c.token_reserved)
          UPDATE ai_usage_counters c SET chat_tokens_reserved=GREATEST(0,c.chat_tokens_reserved-s.token_reserved)
          FROM stale s WHERE c.user_id=s.user_id AND c.usage_day=s.usage_day
          """).param(properties.getRequestTimeoutSeconds()+120).update();}

    private CounterRow counter(long userId,LocalDate day,boolean lock){String suffix=lock?" FOR UPDATE":"";return db.sql("SELECT chat_used,chat_reserved,ocr_used,ocr_reserved,chat_tokens_used,chat_tokens_reserved FROM ai_usage_counters WHERE user_id=? AND usage_day?".replace("usage_day?","usage_day=?")+suffix).param(userId).param(day).query((rs,n)->new CounterRow(rs.getLong("chat_used"),rs.getLong("chat_reserved"),rs.getLong("ocr_used"),rs.getLong("ocr_reserved"),rs.getLong("chat_tokens_used"),rs.getLong("chat_tokens_reserved"))).optional().orElse(new CounterRow(0,0,0,0,0,0));}
    private record FinishRow(String action,String status,LocalDate day){}
    private record CounterRow(long chatUsed,long chatReserved,long ocrUsed,long ocrReserved,long chatTokensUsed,long chatTokensReserved){}
    private static String safeModel(String v){if(v==null)return null;String x=v.replaceAll("[^a-zA-Z0-9._:/-]","");return x.substring(0,Math.min(200,x.length()));}
    private static String safeError(String v){if(v==null)return null;String x=v.replaceAll("[^A-Z0-9_-]","");return x.substring(0,Math.min(40,x.length()));}
}
