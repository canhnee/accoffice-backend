package com.accoffice.ai.usage;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class AiQuotaPolicyService {
    public record Policy(long chatLimit, long ocrLimit, Long tokenLimit,
                         String chatSource, String ocrSource, String tokenSource, long version) {}
    public record Effective(boolean enabled, Long chatLimit, Long ocrLimit, Long tokenLimit,
                            Long effectiveChatLimit, Long effectiveOcrLimit, Long effectiveTokenLimit,
                            Map<String, String> sources, String version) {}
    public record Change(long chatAffected, long ocrAffected, long tokenAffected) {}

    private final JdbcClient db;
    private final AiProperties properties;

    public AiQuotaPolicyService(JdbcClient db, AiProperties properties) {
        this.db = db;
        this.properties = properties;
    }

    @Transactional
    public Policy policy() {
        seedFromEnvironment();
        return db.sql("SELECT chat_daily_limit,ocr_daily_limit,chat_daily_token_limit,chat_source,ocr_source,token_source,version FROM ai_quota_policies WHERE id=1")
                .query((r, n) -> new Policy(r.getLong("chat_daily_limit"), r.getLong("ocr_daily_limit"),
                        r.getObject("chat_daily_token_limit", Long.class), r.getString("chat_source"),
                        r.getString("ocr_source"), r.getString("token_source"), r.getLong("version"))).single();
    }

    public Effective effective(long userId) {
        Policy p = policy();
        var row = db.sql("SELECT enabled,chat_daily_limit::bigint AS chat_daily_limit,ocr_daily_limit::bigint AS ocr_daily_limit,chat_daily_token_limit,quota_version FROM ai_user_quotas WHERE user_id=?")
                .param(userId).query((r, n) -> new UserRow(r.getBoolean("enabled"),
                        r.getObject("chat_daily_limit", Long.class), r.getObject("ocr_daily_limit", Long.class),
                        r.getObject("chat_daily_token_limit", Long.class), r.getLong("quota_version"))).optional().orElse(null);
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("chatDailyLimit", row != null && row.chat != null ? "USER" : p.chatSource());
        sources.put("ocrDailyLimit", row != null && row.ocr != null ? "USER" : p.ocrSource());
        sources.put("chatDailyTokenLimit", row != null && row.token != null ? "USER" : p.tokenSource());
        return new Effective(row == null || row.enabled, row == null ? null : row.chat, row == null ? null : row.ocr, row == null ? null : row.token,
                row != null && row.chat != null ? row.chat : p.chatLimit,
                row != null && row.ocr != null ? row.ocr : p.ocrLimit,
                row != null && row.token != null ? row.token : p.tokenLimit,
                sources, p.version + ":" + (row == null ? 0 : row.version));
    }

    @Transactional
    public Change preview(long chat, long ocr, Long token, String version) {
        Policy p = checkedPolicyVersion(version);
        return affected(p, chat, ocr, token);
    }

    @Transactional
    public Policy updateDefaults(long chat, long ocr, Long token, String version, long actorId) {
        Policy p = checkedPolicyVersion(version);
        validate(chat, ocr, token);
        Change affected = affected(p, chat, ocr, token);
        db.sql("UPDATE ai_quota_policies SET chat_daily_limit=?,ocr_daily_limit=?,chat_daily_token_limit=?,chat_source='DEFAULT',ocr_source='DEFAULT',token_source='DEFAULT',version=version+1,updated_by=?,updated_at=now() WHERE id=1")
                .param(chat).param(ocr).param(token).param(actorId).update();
        audit(actorId, "AI_QUOTA_DEFAULTS_UPDATED", "before=" + values(p) + ";after=" + values(new Policy(chat, ocr, token, "DEFAULT", "DEFAULT", "DEFAULT", p.version + 1)));
        return policy();
    }

    @Transactional
    public Effective updateUser(long userId, Long chat, Long ocr, Long token, Boolean enabled,
                                String version, boolean hasChat, boolean hasOcr, boolean hasToken,
                                boolean hasEnabled, long actorId) {
        Effective before = effective(userId);
        if (version != null && !version.equals(before.version())) throw new BusinessException(ErrorCode.QUOTA_VERSION_CONFLICT, "Chính sách hạn mức đã thay đổi, hãy tải lại trước khi lưu.");
        if (hasChat) validateNullable(chat, 100_000, "chatDailyLimit");
        if (hasOcr) validateNullable(ocr, 10_000, "ocrDailyLimit");
        if (hasToken) validateNullable(token, Long.MAX_VALUE, "chatDailyTokenLimit");
        db.sql("INSERT INTO ai_user_quotas(user_id,chat_daily_limit,ocr_daily_limit,chat_daily_token_limit,enabled,quota_version,updated_by) VALUES (?,?,?,?,COALESCE(?,TRUE),1,?) ON CONFLICT(user_id) DO UPDATE SET chat_daily_limit=CASE WHEN ? THEN ? ELSE ai_user_quotas.chat_daily_limit END, ocr_daily_limit=CASE WHEN ? THEN ? ELSE ai_user_quotas.ocr_daily_limit END, chat_daily_token_limit=CASE WHEN ? THEN ? ELSE ai_user_quotas.chat_daily_token_limit END, enabled=CASE WHEN ? THEN ? ELSE ai_user_quotas.enabled END, quota_version=ai_user_quotas.quota_version+1, updated_by=?,updated_at=now()")
                .param(userId).param(chat).param(ocr).param(token).param(enabled).param(actorId)
                .param(hasChat).param(chat).param(hasOcr).param(ocr).param(hasToken).param(token)
                .param(hasEnabled).param(enabled).param(actorId).update();
        Effective after = effective(userId);
        audit(actorId, "AI_QUOTA_USER_UPDATED", "userId=" + userId + ";before=" + values(before) + ";after=" + values(after));
        return after;
    }

    private Change affected(Policy p, long chat, long ocr, Long token) {
        return new Change(countChanged("chat_daily_limit", chat, p.chatLimit),
                countChanged("ocr_daily_limit", ocr, p.ocrLimit),
                countChanged("chat_daily_token_limit", token, p.tokenLimit));
    }

    private long countChanged(String column, Object value, Object current) {
        String expression = "COALESCE(q." + column + ", p." + column + ") IS DISTINCT FROM ?";
        return db.sql("SELECT COUNT(*) FROM users u CROSS JOIN ai_quota_policies p LEFT JOIN ai_user_quotas q ON q.user_id=u.id WHERE p.id=1 AND " + expression)
                .param(value).query(Long.class).single();
    }

    private Policy checkedPolicyVersion(String version) {
        Policy p = policy();
        if (version == null || !version.equals(Long.toString(p.version())))
            throw new BusinessException(ErrorCode.QUOTA_VERSION_CONFLICT, "Chính sách hạn mức đã thay đổi, hãy tải lại trước khi lưu.");
        return p;
    }

    private void seedFromEnvironment() {
        db.sql("UPDATE ai_quota_policies SET chat_daily_limit=?,ocr_daily_limit=?,chat_daily_token_limit=? WHERE id=1 AND version=1 AND chat_source='ENV' AND ocr_source='ENV' AND token_source='ENV'")
                .param(properties.getDailyChatLimit()).param(properties.getDailyOcrLimit()).param(properties.getDailyChatTokenLimit()).update();
    }

    private static void validate(long chat, long ocr, Long token) {
        if (chat < 0 || chat > 100_000 || ocr < 0 || ocr > 10_000 || token != null && token < 0)
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Hạn mức AI không nằm trong khoảng cho phép.");
    }
    private static void validateNullable(Long value, long max, String field) {
        if (value != null && (value < 0 || value > max)) throw new BusinessException(ErrorCode.INVALID_INPUT, field + " không nằm trong khoảng cho phép.");
    }
    private void audit(long actor, String action, String detail) { db.sql("INSERT INTO activity_log(user_id,action,detail) VALUES (?,?,?)").param(actor).param(action).param(detail).update(); }
    private static String values(Policy p) { return "chatDailyLimit=" + p.chatLimit + ",ocrDailyLimit=" + p.ocrLimit + ",chatDailyTokenLimit=" + p.tokenLimit; }
    private static String values(Effective p) { return "enabled=" + p.enabled + ",chatDailyLimit=" + p.chatLimit + ",ocrDailyLimit=" + p.ocrLimit + ",chatDailyTokenLimit=" + p.tokenLimit; }
    private record UserRow(boolean enabled, Long chat, Long ocr, Long token, long version) {}
}
