package com.accoffice.ai.rag;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

@Service
public class DocumentReviewService {
    public record Approval(@NotBlank String version, @NotBlank @Size(max=80) String family,
                           @NotNull LocalDate validFrom, LocalDate validUntil) {}
    public record Document(long id, String title, String version, String family, LocalDate validFrom,
                           LocalDate validUntil, boolean ambiguous) {}
    public record Request(@Positive long id, @NotBlank String version, @NotNull LocalDate date,
                          @NotBlank @Size(max=150) String phrase, @NotNull @AssertTrue Boolean consent) {}
    public record Passage(long id, int number, String heading, String content) {}
    public record Review(Document document, Instant checkedAt, List<Passage> passages) {}

    private final JdbcClient db;
    private final AiKnowledgeService knowledge;

    public DocumentReviewService(JdbcClient db, AiKnowledgeService knowledge) {
        this.db = db;
        this.knowledge = knowledge;
    }

    public Approval approval(long id) {
        return db.sql("SELECT version, family, valid_from, valid_until FROM ai_document_validity WHERE source_id=?")
                .param(id).query(Approval.class).optional().orElse(null);
    }

    @Transactional
    public void approve(long actor, long id, Approval input) {
        if (input.validUntil() != null && input.validUntil().isBefore(input.validFrom()))
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Ngày kết thúc phải từ ngày bắt đầu.");
        db.sql("""
                SELECT id FROM ai_knowledge_sources WHERE id=? AND enabled AND status='READY'
                AND source_type IN ('ARTICLE','FILE') AND active_version=? FOR UPDATE
                """).param(id).param(input.version()).query(Long.class).optional().orElseThrow(DocumentReviewService::missing);
        db.sql("""
                INSERT INTO ai_document_validity(source_id,version,family,valid_from,valid_until,approved_by)
                VALUES (?,?,?,?,?,?) ON CONFLICT(source_id) DO UPDATE SET
                version=excluded.version, family=excluded.family, valid_from=excluded.valid_from,
                valid_until=excluded.valid_until, approved_by=excluded.approved_by, approved_at=now()
                """).param(id).param(input.version()).param(input.family().strip()).param(input.validFrom())
                .param(input.validUntil()).param(actor).update();
    }

    public void withdraw(long id, String version) {
        db.sql("DELETE FROM ai_document_validity WHERE source_id=? AND version=?").param(id).param(version).update();
    }

    // Apply visibility before counting versions. A restricted source must not leak via an overlap warning.
    private static final String VISIBLE = """
            SELECT s.id,s.title,s.active_version AS version,s.source_type,s.source_ref,
                   v.family,v.valid_from,v.valid_until,
                   (v.family IS NOT NULL AND count(*) OVER (PARTITION BY lower(v.family)) > 1) AS ambiguous
            FROM ai_knowledge_sources s
            JOIN users u ON u.active AND u.id=?
            LEFT JOIN ai_document_validity v ON v.source_id=s.id AND v.version=s.active_version
            LEFT JOIN files f ON s.source_type='FILE' AND f.id=s.source_ref
            WHERE s.enabled AND s.status='READY' AND s.active_version IS NOT NULL
              AND ((s.source_type='ARTICLE' AND EXISTS (SELECT 1 FROM articles a WHERE a.id=s.source_ref))
                OR (f.scope IN ('SHARED','INTERNAL') AND f.status='READY' AND f.deleted_at IS NULL
                    AND (u.role='ADMIN' OR (f.scope='SHARED' AND NOT f.is_internal))))
              AND (v.source_id IS NULL OR (v.valid_from<=? AND (v.valid_until IS NULL OR v.valid_until>=?)))
            """;

    public List<Document> documents(long user, LocalDate date) {
        return db.sql("SELECT id,title,version,family,valid_from,valid_until,ambiguous FROM (" + VISIBLE
                + ") d ORDER BY family,title,id").param(user).param(date).param(date).query(Document.class).list();
    }

    @Transactional(readOnly=true)
    public Review review(long user, Request request) {
        if (!Boolean.TRUE.equals(request.consent())) throw new BusinessException(ErrorCode.INVALID_INPUT);
        String phrase = AiKnowledgeService.fold(request.phrase());
        if (phrase.isBlank()) throw new BusinessException(ErrorCode.INVALID_INPUT);
        Document doc = documents(user, request.date()).stream()
                .filter(d -> d.id()==request.id() && d.version().equals(request.version()) && !d.ambiguous())
                .findFirst().orElseThrow(DocumentReviewService::missing);
        record Hit(Passage passage, AiKnowledgeService.SearchResult source) {}
        List<Hit> hits;
        try (var matches = db.sql("""
                WITH visible AS (
                """ + VISIBLE + """
                )
                SELECT c.id,c.chunk_index,c.heading_path,c.content,d.source_type,d.source_ref
                FROM visible d JOIN ai_document_chunks c ON c.knowledge_source_id=d.id AND c.source_version=d.version
                WHERE d.id=? AND d.version=? AND NOT d.ambiguous
                  AND ((' ' || c.content_folded || ' ') LIKE ? OR coalesce(c.heading_path,'') <> '')
                ORDER BY c.chunk_index
                """).param(user).param(request.date()).param(request.date()).param(doc.id()).param(doc.version())
                .param("% " + phrase + " %")
                .query((rs,n) -> new Hit(
                        new Passage(rs.getLong("id"), rs.getInt("chunk_index")+1, rs.getString("heading_path"), rs.getString("content")),
                        new AiKnowledgeService.SearchResult(rs.getString("source_type"), rs.getString("source_ref"),
                                doc.title(), rs.getString("heading_path"), rs.getString("content"), doc.version(),
                                rs.getLong("id"), doc.id()))).stream()) {
            hits = matches.filter(hit -> contains(hit.passage().heading(), phrase) || contains(hit.passage().content(), phrase))
                    .limit(5).toList();
        }
        if (hits.stream().anyMatch(hit -> !knowledge.isCurrent(hit.source()))) throw missing();
        return new Review(doc, Instant.now(), hits.stream().map(Hit::passage).toList());
    }

    private static boolean contains(String text, String phrase) {
        return (" " + AiKnowledgeService.fold(text) + " ").contains(" " + phrase + " ");
    }

    private static BusinessException missing() {
        return new BusinessException(ErrorCode.NOT_FOUND, "Không xác minh được nguồn. Hãy chọn lại văn bản và ngày tra cứu.");
    }
}
