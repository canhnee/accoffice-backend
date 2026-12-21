package com.accoffice.ai.rag;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.List;

@Service
public class AiPreferences {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcClient db;

    public AiPreferences(JdbcClient db) { this.db = db; }

    public record Settings(boolean excel, List<Reminder> reminders) {}
    public record Schedule(@NotBlank String version, @NotNull LocalDate deadline, @NotNull LocalDateTime remindAt) {}
    public record Reminder(long id, String title, LocalDate deadline, LocalDateTime remindAt, boolean due) {}

    public boolean excel(long user) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM ai_excel_defaults WHERE user_id=?)")
                .param(user).query(Boolean.class).single();
    }

    public void excel(long user, boolean enabled) {
        db.sql(enabled ? "INSERT INTO ai_excel_defaults VALUES (?) ON CONFLICT DO NOTHING"
                       : "DELETE FROM ai_excel_defaults WHERE user_id=?").param(user).update();
    }

    public String exportQuestion(long user, String question) {
        if (AiKnowledgeService.fold(question).matches("xuat (ket qua|danh sach|cac cong ty)( vua loc| vua tra| tren)?")
                && excel(user)) return question.strip() + " ra Excel";
        return question;
    }

    public Settings settings(long user) {
        var today = LocalDate.now(VN);
        var reminders = db.sql("WITH visible AS (" + DocumentReviewService.VISIBLE + """
                )
                SELECT d.id,d.title,d.valid_until AS deadline,
                       r.remind_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS remind_at, r.remind_at<=now() AS due
                FROM visible d JOIN ai_document_reminders r ON r.source_id=d.id
                WHERE r.user_id=? AND NOT d.ambiguous AND d.valid_until IS NOT NULL ORDER BY r.remind_at
                """).param(user).param(today).param(today).param(user).query(Reminder.class).list();
        return new Settings(excel(user), reminders);
    }

    @Transactional
    public void schedule(long user, long id, Schedule input) {
        var today = LocalDate.now(VN);
        var at = input.remindAt().atZone(VN);
        if (at.toLocalDate().isAfter(input.deadline()) || at.toLocalDate().isBefore(today))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Chọn thời điểm từ hôm nay đến hết ngày hiệu lực.");
        db.sql("SELECT source_id FROM ai_document_validity WHERE source_id=? FOR UPDATE")
                .param(id).query(Long.class).optional().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        int rows = db.sql("WITH visible AS (" + DocumentReviewService.VISIBLE + """
                )
                INSERT INTO ai_document_reminders(user_id,source_id,remind_at)
                SELECT ?,id,? FROM visible WHERE id=? AND version=? AND valid_until=? AND NOT ambiguous
                ON CONFLICT(user_id,source_id) DO UPDATE SET remind_at=excluded.remind_at
                """).param(user).param(today).param(today).param(user).param(at.toOffsetDateTime())
                .param(id).param(input.version()).param(input.deadline()).update();
        if (rows!=1) throw new BusinessException(ErrorCode.NOT_FOUND, "Không xác minh được thời hạn của văn bản.");
    }

    public void cancel(long user, long id) {
        db.sql("DELETE FROM ai_document_reminders WHERE user_id=? AND source_id=?").param(user).param(id).update();
    }
}
