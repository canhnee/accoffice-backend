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
    public static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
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
        return readPolicy(false);
    }

    public Effective effective(long userId) {
        return effective(policy(), userRow(userId, false));
    }

    private Effective effective(Policy p, UserRow row) {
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
        Policy p = readPolicy(true);
        if (version == null || !version.equals(Long.toString(p.version()))) throw conflict();
        validate(chat, ocr, token);
        return affected(p, chat, ocr, token);
    }

    @Transactional
    public Policy updateDefaults(long chat, long ocr, Long token, String version, long actorId) {
        Policy p = checkedPolicyVersion(version);
        validate(chat, ocr, token);
        int updated = db.sql("UPDATE ai_quota_policies SET chat_daily_limit=?,ocr_daily_limit=?,chat_daily_token_limit=?,chat_source='DEFAULT',ocr_source='DEFAULT',token_source='DEFAULT',version=version+1,updated_by=?,updated_at=now() WHERE id=1 AND version=?")
                .param(chat).param(ocr).param(token).param(actorId).param(p.version()).update();
        if (updated != 1) throw conflict();
        audit(actorId, "AI_QUOTA_DEFAULTS_UPDATED", "before=" + values(p) + ";after=" + values(new Policy(chat, ocr, token, "DEFAULT", "DEFAULT", "DEFAULT", p.version + 1)));
        return policy();
    }

    @Transactional
    public Effective updateUser(long userId, Long chat, Long ocr, Long token, Boolean enabled,
                                String version, boolean hasChat, boolean hasOcr, boolean hasToken,
                                boolean hasEnabled, long actorId) {
        Policy p = readPolicy(true);
        UserRow current = userRow(userId, true);
        Effective before = effective(p, current);
        if (version == null || !version.equals(before.version())) throw conflict();
        if (hasChat) validateNullable(chat, 100_000, "chatDailyLimit");
        if (hasOcr) validateNullable(ocr, 10_000, "ocrDailyLimit");
        if (hasToken) validateNullable(token, MAX_SAFE_INTEGER, "chatDailyTokenLimit");
        int updated;
        if (current == null) {
            updated = db.sql("INSERT INTO ai_user_quotas(user_id,chat_daily_limit,ocr_daily_limit,chat_daily_token_limit,enabled,quota_version,updated_by) VALUES (?,?,?,?,COALESCE(?,TRUE),1,?) ON CONFLICT(user_id) DO NOTHING")
                    .param(userId).param(hasChat ? chat : null).param(hasOcr ? ocr : null)
                    .param(hasToken ? token : null).param(hasEnabled ? enabled : null).param(actorId).update();
        } else {
            updated = db.sql("UPDATE ai_user_quotas SET chat_daily_limit=CASE WHEN ? THEN ? ELSE chat_daily_limit END,ocr_daily_limit=CASE WHEN ? THEN ? ELSE ocr_daily_limit END,chat_daily_token_limit=CASE WHEN ? THEN ? ELSE chat_daily_token_limit END,enabled=CASE WHEN ? THEN ? ELSE enabled END,quota_version=quota_version+1,updated_by=?,updated_at=now() WHERE user_id=? AND quota_version=?")
                    .param(hasChat).param(chat).param(hasOcr).param(ocr).param(hasToken).param(token)
                    .param(hasEnabled).param(enabled).param(actorId).param(userId).param(current.version).update();
        }
        if (updated != 1) throw conflict();
        Effective after = effective(p, userRow(userId, false));
        audit(actorId, "AI_QUOTA_USER_UPDATED", "userId=" + userId + ";before=" + values(before) + ";after=" + values(after));
        return after;
    }

    private Change affected(Policy p, long chat, long ocr, Long token) {
        return new Change(countChanged("chat_daily_limit", chat, p.chatLimit()),
                countChanged("ocr_daily_limit", ocr, p.ocrLimit()),
                countChanged("chat_daily_token_limit", token, p.tokenLimit()));
    }

    private long countChanged(String column, Object nextDefault, Object currentDefault) {
        String expression = "COALESCE(q." + column + ", ?) IS DISTINCT FROM COALESCE(q." + column + ", ?)";
        return db.sql("SELECT COUNT(*) FROM users u LEFT JOIN ai_user_quotas q ON q.user_id=u.id WHERE " + expression)
                .param(nextDefault).param(currentDefault).query(Long.class).single();
    }

    private Policy checkedPolicyVersion(String version) {
        Policy p = policy();
        if (version == null || !version.equals(Long.toString(p.version())))
            throw conflict();
        return p;
    }

    private Policy readPolicy(boolean lockForShare) {
        String lock = lockForShare ? " FOR SHARE" : "";
        return db.sql("SELECT chat_daily_limit,ocr_daily_limit,chat_daily_token_limit,chat_source,ocr_source,token_source,version FROM ai_quota_policies WHERE id=1" + lock)
                .query((r, n) -> {
                    String chatSource = r.getString("chat_source");
                    String ocrSource = r.getString("ocr_source");
                    String tokenSource = r.getString("token_source");
                    return new Policy("ENV".equals(chatSource) ? properties.getDailyChatLimit() : r.getLong("chat_daily_limit"),
                            "ENV".equals(ocrSource) ? properties.getDailyOcrLimit() : r.getLong("ocr_daily_limit"),
                            "ENV".equals(tokenSource) ? properties.getDailyChatTokenLimit() : r.getObject("chat_daily_token_limit", Long.class),
                            chatSource, ocrSource, tokenSource, r.getLong("version"));
                }).single();
    }

    private UserRow userRow(long userId, boolean lockForUpdate) {
        String lock = lockForUpdate ? " FOR UPDATE" : "";
        return db.sql("SELECT enabled,chat_daily_limit::bigint AS chat_daily_limit,ocr_daily_limit::bigint AS ocr_daily_limit,chat_daily_token_limit,quota_version FROM ai_user_quotas WHERE user_id=?" + lock)
                .param(userId).query((r, n) -> new UserRow(r.getBoolean("enabled"),
                        r.getObject("chat_daily_limit", Long.class), r.getObject("ocr_daily_limit", Long.class),
                        r.getObject("chat_daily_token_limit", Long.class), r.getLong("quota_version"))).optional().orElse(null);
    }

    private static void validate(long chat, long ocr, Long token) {
        if (chat < 0 || chat > 100_000 || ocr < 0 || ocr > 10_000 || token != null && (token < 0 || token > MAX_SAFE_INTEGER))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Hạn mức AI không nằm trong khoảng cho phép.");
    }
    private static void validateNullable(Long value, long max, String field) {
        if (value != null && (value < 0 || value > max)) throw new BusinessException(ErrorCode.INVALID_INPUT, field + " không nằm trong khoảng cho phép.");
    }
    private static BusinessException conflict() {
        return new BusinessException(ErrorCode.QUOTA_VERSION_CONFLICT, "Chính sách hạn mức đã thay đổi, hãy tải lại trước khi lưu.");
    }
    private void audit(long actor, String action, String detail) { db.sql("INSERT INTO activity_log(user_id,action,detail) VALUES (?,?,?)").param(actor).param(action).param(detail).update(); }
    private static String values(Policy p) { return "chatDailyLimit=" + p.chatLimit + ",ocrDailyLimit=" + p.ocrLimit + ",chatDailyTokenLimit=" + p.tokenLimit; }
    private static String values(Effective p) { return "enabled=" + p.enabled + ",chatDailyLimit=" + p.chatLimit + ",ocrDailyLimit=" + p.ocrLimit + ",chatDailyTokenLimit=" + p.tokenLimit; }
    private record UserRow(boolean enabled, Long chat, Long ocr, Long token, long version) {}
}
