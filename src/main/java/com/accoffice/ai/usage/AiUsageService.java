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
    private final AiProperties properties;

    public record Reservation(UUID requestId, UUID messageId, String status, boolean duplicate) {}
    public record Usage(long chatUsed, long chatReserved, long chatLimit,
                        long ocrUsed, long ocrReserved, long ocrLimit, String day) {}

    public AiUsageService(JdbcClient db, AiProperties properties) {
        this.db = db;
        this.properties = properties;
    }

    @Transactional
    public Reservation reserve(long userId, UUID requestId, UUID messageId, String action) {
        LocalDate day = LocalDate.now(VIETNAM);
        db.sql("INSERT INTO ai_usage_counters(user_id, usage_day) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .param(userId).param(day).update();
        CounterRow counter = db.sql("SELECT chat_used, chat_reserved, ocr_used, ocr_reserved FROM ai_usage_counters WHERE user_id=? AND usage_day=? FOR UPDATE")
                .param(userId).param(day).query((rs, n) -> new CounterRow(rs.getLong("chat_used"), rs.getLong("chat_reserved"),
                        rs.getLong("ocr_used"), rs.getLong("ocr_reserved"))).single();

        var existing = db.sql("SELECT message_id, status FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                .param(userId).param(requestId).query((rs, n) -> new Reservation(requestId,
                        rs.getObject("message_id", UUID.class), rs.getString("status"), true)).optional();
        if (existing.isPresent()) return existing.get();

        QuotaRow quota = db.sql("SELECT enabled, chat_daily_limit, ocr_daily_limit FROM ai_user_quotas WHERE user_id=?")
                .param(userId).query((rs, n) -> new QuotaRow(rs.getBoolean("enabled"), rs.getLong("chat_daily_limit"),
                        rs.getLong("ocr_daily_limit"))).optional().orElse(null);
        if (quota != null && !quota.enabled()) throw new BusinessException(ErrorCode.FORBIDDEN, "Tính năng AI đang bị tắt cho tài khoản này.");
        boolean chat = "CHAT".equals(action);
        long limit = quota == null ? (chat ? properties.getDailyChatLimit() : properties.getDailyOcrLimit())
                : (chat ? quota.chatLimit() : quota.ocrLimit());
        long used = chat ? counter.chatUsed() : counter.ocrUsed();
        long reserved = chat ? counter.chatReserved() : counter.ocrReserved();
        if (used + reserved >= limit) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                "Đã dùng hết hạn mức AI hôm nay. Hạn mức sẽ được làm mới lúc 00:00 giờ Việt Nam.");

        db.sql("INSERT INTO ai_usage_logs(user_id, request_id, message_id, action, status, usage_day) VALUES (?, ?, ?, ?, 'RESERVED', ?)")
                .param(userId).param(requestId).param(messageId).param(action).param(day).update();
        db.sql("UPDATE ai_usage_counters SET " + (chat ? "chat_reserved" : "ocr_reserved") + "=" + (chat ? "chat_reserved" : "ocr_reserved") + "+1 WHERE user_id=? AND usage_day=?")
                .param(userId).param(day).update();
        return new Reservation(requestId, messageId, "RESERVED", false);
    }

    @Transactional
    public void finish(long userId, UUID requestId, String result, String model, long promptTokens,
                       long completionTokens, String errorCode) {
        var reservation = db.sql("SELECT action, status, usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=? FOR UPDATE")
                .param(userId).param(requestId)
                .query((rs, n) -> new FinishRow(rs.getString("action"), rs.getString("status"), rs.getObject("usage_day", LocalDate.class)))
                .optional().orElse(null);
        if (reservation == null || !"RESERVED".equals(reservation.status())) return;
        boolean chat = "CHAT".equals(reservation.action());
        String reservedCol = chat ? "chat_reserved" : "ocr_reserved";
        String usedCol = chat ? "chat_used" : "ocr_used";
        boolean billable = "SUCCEEDED".equals(result) || ("STOPPED".equals(result) && completionTokens > 0);
        db.sql("UPDATE ai_usage_counters SET " + reservedCol + "=GREATEST(0," + reservedCol + "-1), " + usedCol + "=" + usedCol + "+? WHERE user_id=? AND usage_day=?")
                .param(billable ? 1 : 0).param(userId).param(reservation.day()).update();
        db.sql("UPDATE ai_usage_logs SET status=?, model=?, prompt_tokens=?, completion_tokens=?, error_code=?, completed_at=now() WHERE user_id=? AND request_id=? AND status='RESERVED'")
                .param(result).param(safeModel(model)).param(Math.max(0, promptTokens)).param(Math.max(0, completionTokens))
                .param(safeError(errorCode)).param(userId).param(requestId).update();
    }

    public Usage usage(long userId) {
        LocalDate day = LocalDate.now(VIETNAM);
        CounterRow c = db.sql("SELECT chat_used, chat_reserved, ocr_used, ocr_reserved FROM ai_usage_counters WHERE user_id=? AND usage_day=?")
                .param(userId).param(day).query((rs, n) -> new CounterRow(rs.getLong("chat_used"), rs.getLong("chat_reserved"),
                        rs.getLong("ocr_used"), rs.getLong("ocr_reserved"))).optional().orElse(new CounterRow(0, 0, 0, 0));
        QuotaRow q = db.sql("SELECT enabled, chat_daily_limit, ocr_daily_limit FROM ai_user_quotas WHERE user_id=?")
                .param(userId).query((rs, n) -> new QuotaRow(rs.getBoolean("enabled"), rs.getLong("chat_daily_limit"),
                        rs.getLong("ocr_daily_limit"))).optional().orElse(null);
        return new Usage(c.chatUsed(), c.chatReserved(),
                q == null ? properties.getDailyChatLimit() : q.chatLimit(),
                c.ocrUsed(), c.ocrReserved(),
                q == null ? properties.getDailyOcrLimit() : q.ocrLimit(), day.toString());
    }

    @Scheduled(fixedDelayString = "${app.ai.reservation-recovery-ms:60000}")
    @Transactional
    public void recoverAbandonedReservations() {
        db.sql("""
            WITH stale AS (
              UPDATE ai_usage_logs SET status='FAILED', error_code='INTERRUPTED', completed_at=now()
              WHERE status='RESERVED' AND created_at < now() - make_interval(secs => ?)
              RETURNING user_id, usage_day, action
            ), grouped AS (
              SELECT user_id, usage_day, count(*) FILTER (WHERE action='CHAT') AS chat_count,
                     count(*) FILTER (WHERE action='OCR') AS ocr_count
              FROM stale GROUP BY user_id, usage_day
            )
            UPDATE ai_usage_counters c SET chat_reserved=GREATEST(0,c.chat_reserved-g.chat_count),
              ocr_reserved=GREATEST(0,c.ocr_reserved-g.ocr_count)
            FROM grouped g WHERE c.user_id=g.user_id AND c.usage_day=g.usage_day
            """).param(properties.getRequestTimeoutSeconds()+120).update();
    }

    private record FinishRow(String action, String status, LocalDate day) {}
    private record CounterRow(long chatUsed, long chatReserved, long ocrUsed, long ocrReserved) {}
    private record QuotaRow(boolean enabled, long chatLimit, long ocrLimit) {}
    private static String safeModel(String model) { return model == null ? null : model.replaceAll("[^a-zA-Z0-9._:/-]", "").substring(0, Math.min(200, model.replaceAll("[^a-zA-Z0-9._:/-]", "").length())); }
    private static String safeError(String value) { return value == null ? null : value.replaceAll("[^A-Z0-9_-]", "").substring(0, Math.min(40, value.replaceAll("[^A-Z0-9_-]", "").length())); }
}
