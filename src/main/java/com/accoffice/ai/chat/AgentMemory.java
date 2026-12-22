package com.accoffice.ai.chat;

import com.accoffice.ai.chat.ChatRoute.Kind;
import com.accoffice.ai.chat.ConversationFilterTool.PersonalFileCriteria;
import com.accoffice.ai.rag.AiKnowledgeService;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Rebuild only short-lived filters from consecutive completed local turns. Never send these turns to a model. */
final class AgentMemory {
    private AgentMemory() {}
    private record Turn(String model, String question) {}

    static boolean candidate(Kind kind, String text) {
        if ((kind == Kind.CHAT || kind == Kind.VAT) && VatTool.followUp(text)) return true;
        if (kind != Kind.CHAT && kind != Kind.PERSONAL_FILES && kind != Kind.DOCUMENTS) return false;
        String q = AiKnowledgeService.fold(text);
        if (q.length()>140 || q.matches(".*\\b(la gi|huong dan|cach|tra cuu|giai thich|xuat|mo|tao|xoa|dinh nghia|quy trinh|chinh sach)\\b.*"))
            return false;
        return q.matches("(con|the|vay|chi|trong so do|trong do|loc|bo|o|tai|bao nhieu|co bao nhieu|hom nay|hom qua|tuan nay|thang nay)( .*)?")
                || q.matches("(pdf|excel|word|docx|xlsx|anh|mp4|video|txt|zip)( thi sao)?");
    }

    static ChatRoute resolve(JdbcClient db, long userId, UUID conversation, String text, ChatRoute initial) {
        List<Turn> history = db.sql("""
                WITH turns AS (
                    SELECT m.id,m.role,m.status,m.seq,m.created_at,
                           lag(m.role) OVER w AS previous_role, lag(m.content) OVER w AS question
                    FROM (SELECT id,role,status,seq,created_at,CASE WHEN role='USER' THEN content END AS content FROM ai_messages
                          WHERE conversation_id=? ORDER BY seq DESC LIMIT 12) m
                    WINDOW w AS (ORDER BY m.seq)
                )
                SELECT CASE WHEN t.status='COMPLETED' AND t.role='ASSISTANT' AND t.previous_role='USER'
                            AND l.status='SUCCEEDED' THEN l.model ELSE '' END AS model, t.question
                FROM turns t LEFT JOIN ai_usage_logs l ON l.message_id=t.id AND l.user_id=?
                WHERE t.created_at >= now() - interval '15 minutes'
                  AND (t.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
                ORDER BY t.seq DESC
                """).param(conversation).param(userId).query(Turn.class).list();
        if (history.isEmpty()) return initial;
        String model = history.get(0).model();
        String q = AiKnowledgeService.fold(text);
        if ("local-VAT".equals(model) && VatTool.followUp(text)) {
            for (int i = 0; i < history.size(); i += 2) {
                Turn prior = history.get(i);
                if (!"local-VAT".equals(prior.model())) break;
                if (!VatTool.followUp(prior.question()))
                    return new ChatRoute(Kind.VAT, prior.question());
                if (!VatTool.validFollowUp(prior.question())) break;
            }
            return ChatRoute.of(Kind.VAT);
        }
        if ("local-MY_USAGE".equals(model) && q.matches("(con|the|vay) (ocr|chat|token)( thi sao)?"))
            return ChatRoute.of(Kind.MY_USAGE);
        if (("local-BUSINESS".equals(model) || "local-BUSINESS_FILTER".equals(model))
                && initial.kind()==Kind.CHAT && q.matches(".*\\b(o|tai|loc|hoat dong|tam ngung|ngung|cong ty|doanh nghiep)\\b.*")
                && ConversationFilterTool.parseBusinessFilter(text)!=null)
            return new ChatRoute(Kind.BUSINESS_FILTER, text);
        if (!"local-PERSONAL_FILES".equals(model)) return initial;
        if (ChatRoute.personalScope(q).kind()==Kind.FILE_SCOPE) return ChatRoute.of(Kind.FILE_SCOPE);
        if (q.matches(".*\\b(hoa don|cong ty|doanh nghiep|mst|luot|tien|bhxh|chuyen doi|ky so|phan mem)\\b.*")) return initial;
        LocalDate today = LocalDate.now(ConversationFilterTool.VN_ZONE);
        var current = ConversationFilterTool.parsePersonalFileCriteria(text, today);
        if (!current.filtered()) return initial;
        // A date on its own can refine a count, but "hôm nay thời tiết thế nào" starts another topic.
        if (!current.hasFileTypeFilter() && initial.kind()!=Kind.PERSONAL_FILES
                && !q.matches(".*\\b(tep|file|tap tin|tai lieu|tai len)\\b.*")
                && !q.matches("(?:(?:con|the|vay|chi|trong so do|trong do|loc|tinh|ngay|tu|den|het|bao nhieu|co|thi sao|nua|nhi|hom nay|hom qua|tuan nay|thang nay|[0-9]+) ?)+"))
            return initial;
        for (int i=0; i<history.size(); i+=2) {
            Turn turn = history.get(i);
            if (!"local-PERSONAL_FILES".equals(turn.model())) break;
            var prior = ConversationFilterTool.parsePersonalFileCriteria(turn.question(), today);
            if (prior.invalidDateRaw()!=null || !prior.unsupportedCriteria().isEmpty()) break;
            current = merge(prior,current);
            if (!candidate(Kind.PERSONAL_FILES,turn.question())) break;
        }
        return new ChatRoute(Kind.PERSONAL_FILES, "", List.of(), current);
    }

    static PersonalFileCriteria merge(PersonalFileCriteria previous, PersonalFileCriteria next) {
        var date = next.fromDate()!=null ? next : previous;
        var types = next.hasFileTypeFilter() ? next : previous;
        return new PersonalFileCriteria(true, date.fromDate(), date.toDateExclusive(), date.dateLabel(),
                types.includeFileTypes(), types.includeFileTypeLabels(), types.excludeFileTypes(),
                types.excludeFileTypeLabels(), next.invalidDateRaw(), next.unsupportedCriteria());
    }
}