package com.accoffice.ai.rag;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.common.storage.MinioStorageService;
import com.accoffice.library.model.Article;
import com.accoffice.library.repository.ArticleRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Service
public class AiKnowledgeService {
    private static final Pattern HEADING = Pattern.compile("(?m)^(#{1,6})\\s+(.+)$");
    private static final Set<String> STOP = Set.of("cua", "la", "va", "cho", "the", "mot", "nhung", "cach", "gi", "nao", "toi", "ban", "giup", "voi", "trong", "khi", "tai", "ve", "co", "khong", "duoc", "lam", "sao", "theo", "huong", "dan", "acc office", "accoffice");
    private final JdbcClient db;
    private final ArticleRepository articles;
    private final AiGatewayClient gateway;
    private final AiProperties properties;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final MinioStorageService storage;

    public record SourceView(long id, long articleId, String title, boolean enabled, String status,
                             String activeVersion, int chunkCount, String updatedAt, String lastError, String sourceType) {}
    public record SearchResult(String sourceType, String sourceRef, String title, String heading,
                               String excerpt, String version, long chunkId, long sourceId) {}
    private record Job(long id, long sourceId, String sourceType, long sourceRef, String version) {}
    private record Chunk(int index, String heading, String text) {}
    private record Candidate(long id, long sourceId, String sourceType, long sourceRef, String version, String title,
                             String heading, String content, String folded, String embeddingModel) {}
    private record Ranked(Candidate candidate, double score) {}
    private record LibraryFileRow(long id, String name, String minioKey, long size, int currentVersion, String updatedAt) {}

    public AiKnowledgeService(JdbcClient db, ArticleRepository articles, AiGatewayClient gateway,
                              AiProperties properties, ObjectMapper mapper, PlatformTransactionManager txManager,
                              MinioStorageService storage) {
        this.db = db;
        this.articles = articles;
        this.gateway = gateway;
        this.properties = properties;
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(txManager);
        this.storage = storage;
    }

    public List<SourceView> listSources() {
        return db.sql("""
                SELECT id, source_ref, title, enabled, status, active_version, chunk_count, updated_at, last_error, source_type
                FROM (
                    SELECT COALESCE(s.id, 0) AS id, a.id AS source_ref, a.title,
                           COALESCE(s.enabled, FALSE) AS enabled, COALESCE(s.status, 'NOT_INDEXED') AS status,
                           s.active_version, COALESCE(s.chunk_count, 0) AS chunk_count,
                           COALESCE(s.updated_at, a.updated_at) AS updated_at, s.last_error, 'ARTICLE' AS source_type
                    FROM articles a LEFT JOIN ai_knowledge_sources s
                      ON s.source_type='ARTICLE' AND s.source_ref=a.id
                    UNION ALL
                    SELECT COALESCE(s.id, 0) AS id, f.id AS source_ref, f.name AS title,
                           COALESCE(s.enabled, FALSE) AS enabled, COALESCE(s.status, 'NOT_INDEXED') AS status,
                           s.active_version, COALESCE(s.chunk_count, 0) AS chunk_count,
                           COALESCE(s.updated_at, f.created_at) AS updated_at, s.last_error, 'FILE' AS source_type
                    FROM files f LEFT JOIN ai_knowledge_sources s
                      ON s.source_type='FILE' AND s.source_ref=f.id
                    WHERE f.scope IN ('SHARED', 'INTERNAL') AND f.status = 'READY' AND f.deleted_at IS NULL
                      AND LOWER(f.name) ~ '\\.(pdf|docx|txt|md|csv|json|xml)$'
                ) all_sources
                ORDER BY updated_at DESC, source_ref DESC
                """).query((rs, n) -> new SourceView(rs.getLong("id"), rs.getLong("source_ref"), rs.getString("title"),
                rs.getBoolean("enabled"), rs.getString("status"), rs.getString("active_version"), rs.getInt("chunk_count"),
                rs.getObject("updated_at").toString(), rs.getString("last_error"), rs.getString("source_type"))).list();
    }

    @Transactional
    public SourceView reindexArticle(long articleId) {
        return reindexSource("ARTICLE", articleId);
    }

    @Transactional
    public SourceView reindexSource(String rawType, long sourceRef) {
        String sourceType = normalizeType(rawType);
        String version = resolveSourceVersion(sourceType, sourceRef);
        SourceState src = db.sql("SELECT id, active_version, enabled FROM ai_knowledge_sources WHERE source_type=? AND source_ref=? FOR UPDATE")
                .param(sourceType).param(sourceRef).query((rs,n)->new SourceState(rs.getLong("id"),rs.getString("active_version"),rs.getBoolean("enabled"))).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (!src.enabled()) throw new BusinessException(ErrorCode.INVALID_INPUT, "Hãy cho phép sử dụng tài liệu trong kho kiến thức trước.");
        // Reindex is a new authorization/version boundary: do not keep the
        // previous active version usable while the replacement is processing.
        db.sql("UPDATE ai_knowledge_sources SET status='PENDING',active_version=NULL,last_error=NULL,updated_at=now() WHERE id=?").param(src.id()).update();
        db.sql("INSERT INTO ai_index_jobs(knowledge_source_id,source_version,status,attempts) VALUES (?,?,'PENDING',0) ON CONFLICT(knowledge_source_id,source_version) DO UPDATE SET status='PENDING',attempts=0,error_code=NULL,updated_at=now()")
                .param(src.id()).param(version).update();
        return source(sourceType, sourceRef);
    }

    @Transactional
    public SourceView selectArticle(long articleId, boolean enabled, long adminId) {
        return selectSource("ARTICLE", articleId, enabled, adminId);
    }

    @Transactional
    public SourceView selectSource(String rawType, long sourceRef, boolean enabled, long adminId) {
        String sourceType = normalizeType(rawType);
        String title = resolveSourceTitle(sourceType, sourceRef);
        String version = resolveSourceVersion(sourceType, sourceRef);
        var existing = db.sql("SELECT id, active_version, enabled FROM ai_knowledge_sources WHERE source_type=? AND source_ref=? FOR UPDATE")
                .param(sourceType).param(sourceRef).query((rs, n) -> new SourceState(rs.getLong("id"), rs.getString("active_version"), rs.getBoolean("enabled"))).optional();
        if (!enabled) {
            if (existing.isEmpty()) db.sql("INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,enabled_by) VALUES (?,?,?,FALSE,'REVOKED',?)")
                    .param(sourceType).param(sourceRef).param(title).param(adminId).update();
            else db.sql("UPDATE ai_knowledge_sources SET enabled=FALSE, active_version=NULL, status='REVOKED', updated_at=now(), enabled_by=? WHERE id=?")
                    .param(adminId).param(existing.get().id()).update();
            if (existing.isPresent()) invalidateMessagesForSource(existing.get().id());
            // Invalidate conversation summaries that reference revoked content so context does not leak it.
            db.sql("""
                UPDATE ai_conversations c SET summary='', summary_upto_seq=0, updated_at=now()
                WHERE EXISTS (
                    SELECT 1 FROM ai_messages m
                    JOIN ai_message_sources ms ON ms.assistant_message_id=m.id
                    JOIN ai_knowledge_sources s ON s.id=ms.knowledge_source_id
                    WHERE m.conversation_id=c.id AND s.source_type=? AND s.source_ref=?
                      AND m.seq <= c.summary_upto_seq
                )
                """).param(sourceType).param(sourceRef).update();
            // Defense-in-depth with V14: detach citations from chunks before deleting them so the
            // ai_message_sources rows survive even on a schema where the FK still cascades.
            if (existing.isPresent()) {
                db.sql("UPDATE ai_message_sources SET chunk_id=NULL WHERE knowledge_source_id=?").param(existing.get().id()).update();
                db.sql("DELETE FROM ai_document_chunks WHERE knowledge_source_id=?").param(existing.get().id()).update();
            }
            return source(sourceType, sourceRef);
        }
        if (existing.isEmpty()) {
            db.sql("INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,enabled_by) VALUES (?,?,?,TRUE,'PENDING',?)")
                    .param(sourceType).param(sourceRef).param(title).param(adminId).update();
        } else {
            db.sql("UPDATE ai_knowledge_sources SET title=?, enabled=TRUE, status=CASE WHEN active_version=? THEN status ELSE 'PENDING' END, updated_at=now(), enabled_by=? WHERE id=?")
                    .param(title).param(version).param(adminId).param(existing.get().id()).update();
        }
        var src = db.sql("SELECT id, active_version, enabled FROM ai_knowledge_sources WHERE source_type=? AND source_ref=?")
                .param(sourceType).param(sourceRef).query((rs, n) -> new SourceState(rs.getLong("id"), rs.getString("active_version"), rs.getBoolean("enabled"))).single();
        // Any state change (new version, re-enable after REVOKED, first enable) must guarantee a PENDING job:
        // revoke deletes all chunks, and a leftover READY job for the same version would never re-index them.
        boolean wasEnabled = existing.map(SourceState::enabled).orElse(false);
        if (!version.equals(src.activeVersion()) || !wasEnabled) enqueueForcePending(src.id(), version);
        return source(sourceType, sourceRef);
    }

    @Transactional
    public void articleChanged(long articleId) {
        var source = db.sql("SELECT id, enabled FROM ai_knowledge_sources WHERE source_type='ARTICLE' AND source_ref=? FOR UPDATE")
                .param(articleId).query((rs, n) -> new SourceState(rs.getLong("id"), null, rs.getBoolean("enabled"))).optional();
        if (source.isEmpty()) return;
        Article article = articles.findById(articleId).orElse(null);
        if (article == null) { articleDeleted(articleId); return; }
        if (!source.get().enabled()) return;
        String version = fingerprint(article);
        db.sql("UPDATE ai_knowledge_sources SET title=?, active_version=NULL, status='PENDING', updated_at=now() WHERE id=?")
                .param(article.getTitle()).param(source.get().id()).update();
        enqueueForcePending(source.get().id(), version);
    }

    @Transactional
    public void articleDeleted(long articleId) {
        // Invalidate summaries that referenced this article before deleting chunks.
        db.sql("""
            UPDATE ai_conversations c SET summary='', summary_upto_seq=0, updated_at=now()
            WHERE EXISTS (
                SELECT 1 FROM ai_messages m
                JOIN ai_message_sources ms ON ms.assistant_message_id=m.id
                JOIN ai_knowledge_sources s ON s.id=ms.knowledge_source_id
                WHERE m.conversation_id=c.id AND s.source_type='ARTICLE' AND s.source_ref=?
                  AND m.seq <= c.summary_upto_seq
            )
            """).param(articleId).update();
        // Detach citations before chunk deletion (see revoke path note).
        db.sql("UPDATE ai_messages m SET knowledge_invalidated=TRUE, knowledge_invalidated_at=COALESCE(knowledge_invalidated_at,now()) WHERE m.knowledge_dependent=TRUE AND m.id IN (SELECT ms.assistant_message_id FROM ai_message_sources ms JOIN ai_knowledge_sources s ON s.id=ms.knowledge_source_id WHERE s.source_type='ARTICLE' AND s.source_ref=?)")
                .param(articleId).update();
        db.sql("UPDATE ai_message_sources ms SET chunk_id=NULL WHERE ms.knowledge_source_id IN (SELECT id FROM ai_knowledge_sources WHERE source_type='ARTICLE' AND source_ref=?)")
                .param(articleId).update();
        db.sql("DELETE FROM ai_document_chunks c USING ai_knowledge_sources s WHERE c.knowledge_source_id=s.id AND s.source_type='ARTICLE' AND s.source_ref=?")
                .param(articleId).update();
        db.sql("UPDATE ai_knowledge_sources SET enabled=FALSE, active_version=NULL, status='REVOKED', updated_at=now(), last_error='SOURCE_DELETED' WHERE source_type='ARTICLE' AND source_ref=?")
                .param(articleId).update();
        db.sql("UPDATE ai_index_jobs j SET status='CANCELLED', updated_at=now() FROM ai_knowledge_sources s WHERE j.knowledge_source_id=s.id AND s.source_type='ARTICLE' AND s.source_ref=? AND j.status IN ('PENDING','PROCESSING')")
                .param(articleId).update();
    }

    public List<SearchResult> searchArticles(long userId, String question, int topK) {
        boolean admin = db.sql("SELECT role='ADMIN' FROM users WHERE id=? AND active")
                .param(userId).query(Boolean.class).optional().orElseThrow(() ->
                        new BusinessException(ErrorCode.NOT_FOUND, "Tài khoản không khả dụng."));
        String foldedQuestion = RagEvidence.canonical(fold(question));
        // Use only folded alphanumerics for the tsquery, never raw user syntax.
        String focused = foldedQuestion.replaceAll("\\b(quy trinh|noi bo|tai lieu|tra loi|tham chieu|may ngay|bao lau|truoc bao|mot cau|ngan gon|cong ty|thong tin)\\b", " ");
        var terms = java.util.Arrays.stream(focused.split(" "))
                .filter(t -> t.length() >= 2 && !STOP.contains(t)).distinct().limit(24).toList();
        if (terms.isEmpty()) return List.of();
        String query = String.join(" | ", terms.stream().map(RagEvidence::searchTerm).toList());
        String keywords = String.join(" ", terms);
        List<Candidate> candidates = db.sql("""
                SELECT c.id, s.id AS source_id, s.source_type, s.source_ref, c.source_version, c.title,
                       c.heading_path, c.content, c.content_folded, c.embedding_model
                FROM ai_document_chunks c JOIN ai_knowledge_sources s ON s.id=c.knowledge_source_id
                LEFT JOIN articles a ON s.source_type='ARTICLE' AND a.id=s.source_ref
                LEFT JOIN files f ON s.source_type='FILE' AND f.id=s.source_ref
                WHERE s.source_type IN ('ARTICLE','FILE') AND s.enabled=TRUE AND s.status='READY'
                  AND s.active_version=c.source_version
                  AND ((s.source_type='ARTICLE' AND a.id IS NOT NULL)
                    OR (s.source_type='FILE' AND f.id IS NOT NULL AND f.scope IN ('SHARED','INTERNAL') AND (? OR (f.scope='SHARED' AND NOT f.is_internal)) AND f.status='READY' AND f.deleted_at IS NULL))
                  AND (c.search_vector @@ to_tsquery('simple', ?) OR c.content_folded LIKE ?)
                ORDER BY ts_rank(c.search_vector, to_tsquery('simple', ?)) DESC, s.id, c.chunk_index LIMIT 500
                """).param(admin).param(query).param("%" + keywords + "%").param(query)
                .query((rs, n) -> new Candidate(rs.getLong("id"), rs.getLong("source_id"), rs.getString("source_type"),
                rs.getLong("source_ref"), rs.getString("source_version"), rs.getString("title"), rs.getString("heading_path"),
                rs.getString("content"), rs.getString("content_folded"), rs.getString("embedding_model"))).list();
        var lexical = candidates.stream().map(c -> new Ranked(c, lexicalScore(keywords, c.folded(), c.title())))
                .filter(r -> r.score() >= 1.0).sorted(Comparator.comparingDouble(Ranked::score).reversed()).limit(40).toList();
        List<Ranked> vector = List.of();
        String model = properties.getEmbeddingModel();
        boolean hasVectors = false;
        if (!model.isBlank()) {
            try {
                // Fails with a grammar error when the optional pgvector column is absent (V13 no-op install).
                hasVectors = db.sql("SELECT EXISTS(SELECT 1 FROM ai_document_chunks WHERE embedding_model=? AND embedding_vector IS NOT NULL)")
                        .param(model).query(Boolean.class).single();
            } catch (Exception ignored) { /* keyword/full-text retrieval still works without pgvector. */ }
        }
        if (hasVectors) {
            try {
                List<Double> queryVector = gateway.embed("query: " + question);
                if (!queryVector.isEmpty() && queryVector.size() <= 2_000) {
                    String vectorLiteral = mapper.writeValueAsString(queryVector);
                    vector = db.sql("""
                            SELECT c.id, s.id AS source_id, s.source_type, s.source_ref, c.source_version, c.title,
                                   c.heading_path, c.content, c.content_folded, c.embedding_model,
                                   c.embedding_vector <=> CAST(? AS vector) AS distance
                            FROM ai_document_chunks c JOIN ai_knowledge_sources s ON s.id=c.knowledge_source_id
                            LEFT JOIN articles a ON s.source_type='ARTICLE' AND a.id=s.source_ref
                            LEFT JOIN files f ON s.source_type='FILE' AND f.id=s.source_ref
                            WHERE s.source_type IN ('ARTICLE','FILE') AND s.enabled=TRUE AND s.status='READY'
                              AND s.active_version=c.source_version AND c.embedding_vector IS NOT NULL
                              AND ((s.source_type='ARTICLE' AND a.id IS NOT NULL)
                                OR (s.source_type='FILE' AND f.id IS NOT NULL AND f.scope IN ('SHARED','INTERNAL') AND (? OR (f.scope='SHARED' AND NOT f.is_internal)) AND f.status='READY' AND f.deleted_at IS NULL))
                              AND c.embedding_model=? AND vector_dims(c.embedding_vector)=?
                            ORDER BY c.embedding_vector <=> CAST(? AS vector) LIMIT 40
                            """).param(vectorLiteral).param(admin).param(model).param(queryVector.size()).param(vectorLiteral)
                            .query((rs,n)->new Ranked(new Candidate(rs.getLong("id"),rs.getLong("source_id"),rs.getString("source_type"),
                                    rs.getLong("source_ref"),rs.getString("source_version"),rs.getString("title"),rs.getString("heading_path"),
                                    rs.getString("content"),rs.getString("content_folded"),rs.getString("embedding_model")),
                                    1.0-rs.getDouble("distance"))).list();
                }
            } catch (Exception ignored) { /* PostgreSQL full-text remains available when embeddings are unavailable. */ }
        }
        var ranks = new java.util.LinkedHashMap<Long, Double>();
        addRanks(ranks, lexical);
        // E5 has a high cosine baseline. A generic shared word alone is insufficient evidence.
        double strong = model.contains("e5") ? 0.89 : 0.75;
        addRanks(ranks, vector.stream().filter(r -> r.score() >= strong ||
                (r.score() >= 0.50 && lexicalScore(keywords, r.candidate().folded(), r.candidate().title()) >= 1.0)).toList());
        var byId = new java.util.HashMap<Long, Candidate>();
        candidates.forEach(c -> byId.put(c.id(), c));
        vector.forEach(r -> byId.put(r.candidate().id(), r.candidate()));
        return ranks.entrySet().stream().sorted(Map.Entry.<Long, Double>comparingByValue().reversed()).limit(Math.max(1, Math.min(8, topK)))
                .map(e -> {
                    Candidate c = byId.get(e.getKey());
                    return new SearchResult(c.sourceType(), Long.toString(c.sourceRef()), c.title(), c.heading(), RagEvidence.excerpt(c.content(), terms), c.version(), c.id(), c.sourceId());
                }).toList();
    }

    public List<SearchResult> searchBhxh(String question, int topK) {
        String folded = fold(question);
        if (!(folded.contains("bhxh") || folded.contains("bao hiem xa hoi"))) return List.of();
        String code = firstMatch(question, "(?<!\\d)\\d{3,12}(?!\\d)");
        String area = folded.replace("bao hiem xa hoi", "bhxh").replaceAll("\\btp\\b", "thanh pho");
        String commune = areaAfter(area, "xa|phuong|thi tran");
        String province = areaAfter(area, "tinh|thanh pho");
        if (code == null && commune == null && province == null) return List.of();
        StringBuilder sql = new StringBuilder("SELECT id, ma_tinh, ten_tinh, ma_xa, ten_xa, ma_cq, ten_cq FROM bhxh WHERE 1=1");
        var params = new ArrayList<Object>();
        if (code != null) {
            sql.append(" AND (ma_cq=? OR ma_xa=? OR ma_tinh=?)");
            params.add(code); params.add(code); params.add(code);
        }
        addAreaFilter(sql, params, "ten_xa", commune);
        addAreaFilter(sql, params, "ten_tinh", province);
        sql.append(" ORDER BY ten_tinh, ten_xa LIMIT 101");
        var spec = db.sql(sql.toString()); for (Object p : params) spec = spec.param(p);
        var rows = spec.query((rs, n) -> new BhxhRow(rs.getLong("id"), rs.getString("ma_tinh"), rs.getString("ten_tinh"),
                rs.getString("ma_xa"), rs.getString("ten_xa"), rs.getString("ma_cq"), rs.getString("ten_cq"))).list();
        if (rows.size() != 1) return List.of(); // multiple or no matches require a more specific province/commune from the user
        BhxhRow r = rows.get(0);
        String version = fingerprint(r.toString());
        String content = "Địa bàn: " + r.communeName() + ", " + r.provinceName() + ". Mã cơ quan BHXH: " + r.agencyCode() + ". Tên cơ quan: " + r.officeName() + ". Mã tỉnh: " + r.provinceCode() + "; mã xã: " + r.communeCode() + ".";
        return List.of(new SearchResult("BHXH", Long.toString(r.id()), "Danh mục cơ quan BHXH", r.communeName() + " · " + r.provinceName(), content, version, r.id(), 0));
    }

    public boolean hasKnowledgeSources() {
        return db.sql("SELECT EXISTS(SELECT 1 FROM ai_knowledge_sources WHERE enabled=TRUE AND status='READY' AND active_version IS NOT NULL)")
                .query(Boolean.class).single();
    }

    public boolean isCurrent(SearchResult result) {
        try {
            long id = Long.parseLong(result.sourceRef());
            if ("ARTICLE".equals(result.sourceType())) {
                Article article = articles.findById(id).orElse(null);
                if (article == null || !result.version().equals(fingerprint(article))) return false;
                return db.sql("SELECT EXISTS(SELECT 1 FROM ai_knowledge_sources s JOIN ai_document_chunks c ON c.knowledge_source_id=s.id WHERE s.source_type='ARTICLE' AND s.source_ref=? AND s.enabled=TRUE AND s.status='READY' AND s.active_version=? AND c.id=? AND c.source_version=s.active_version)")
                        .param(id).param(result.version()).param(result.chunkId()).query(Boolean.class).single();
            }
            if ("FILE".equals(result.sourceType())) {
                LibraryFileRow file = findLiveFile(id);
                if (file == null || !result.version().equals(fingerprint(file))) return false;
                return db.sql("SELECT EXISTS(SELECT 1 FROM ai_knowledge_sources s JOIN ai_document_chunks c ON c.knowledge_source_id=s.id WHERE s.source_type='FILE' AND s.source_ref=? AND s.enabled=TRUE AND s.status='READY' AND s.active_version=? AND c.id=? AND c.source_version=s.active_version)")
                        .param(id).param(result.version()).param(result.chunkId()).query(Boolean.class).single();
            }
            if ("BHXH".equals(result.sourceType())) {
                var row = db.sql("SELECT ma_tinh,ten_tinh,ma_xa,ten_xa,ma_cq,ten_cq FROM bhxh WHERE id=?")
                        .param(id).query((rs,n)->new BhxhRow(id,rs.getString("ma_tinh"),rs.getString("ten_tinh"),rs.getString("ma_xa"),rs.getString("ten_xa"),rs.getString("ma_cq"),rs.getString("ten_cq"))).optional();
                return row.isPresent() && result.version().equals(fingerprint(row.get().toString()));
            }
        } catch (RuntimeException ignored) { return false; }
        return false;
    }

    public SearchResult openSource(long userId, UUID messageId, int citation) {
        return db.sql("""
                SELECT m.conversation_id, cv.user_id, u.role AS user_role, m.knowledge_invalidated, ms.source_type, ms.source_ref, ms.source_title, ms.heading_path,
                       ms.excerpt, ms.source_version, ms.knowledge_source_id, s.enabled, s.status, s.active_version,
                       a.id AS article_id, f.id AS file_id, f.scope AS file_scope, f.is_internal AS file_internal, f.status AS file_status, f.deleted_at AS file_deleted_at,
                       c.content, c.source_version AS chunk_version,
                       h.id AS bhxh_id, h.ma_tinh, h.ten_tinh, h.ma_xa, h.ten_xa, h.ma_cq, h.ten_cq
                FROM ai_message_sources ms JOIN ai_messages m ON m.id=ms.assistant_message_id
                JOIN ai_conversations cv ON cv.id=m.conversation_id
                JOIN users u ON u.id=cv.user_id
                LEFT JOIN ai_knowledge_sources s ON s.id=ms.knowledge_source_id
                LEFT JOIN articles a ON ms.source_type='ARTICLE' AND a.id::text=ms.source_ref
                LEFT JOIN files f ON ms.source_type='FILE' AND f.id::text=ms.source_ref
                LEFT JOIN ai_document_chunks c ON c.id=ms.chunk_id
                LEFT JOIN bhxh h ON ms.source_type='BHXH' AND h.id::text=ms.source_ref
                WHERE ms.assistant_message_id=? AND ms.citation_no=? AND cv.user_id=? AND cv.deleted_at IS NULL
                """).param(messageId).param(citation).param(userId)
                .query((rs, n) -> {
                    String type = rs.getString("source_type");
                    if (rs.getBoolean("knowledge_invalidated"))
                        throw new BusinessException(ErrorCode.NOT_FOUND, "Nguồn này đã được cập nhật hoặc thu hồi.");
                    if ("ARTICLE".equals(type) && (!rs.getBoolean("enabled") || !"READY".equals(rs.getString("status"))
                            || !rs.getString("source_version").equals(rs.getString("active_version"))
                            || rs.getLong("article_id") == 0 || !rs.getString("source_version").equals(rs.getString("chunk_version"))))
                        throw new BusinessException(ErrorCode.NOT_FOUND, "Nguồn này đã được cập nhật hoặc thu hồi.");
                    if ("FILE".equals(type)) {
                        String fileScope = rs.getString("file_scope");
                        if (!rs.getBoolean("enabled") || !"READY".equals(rs.getString("status"))
                                || !rs.getString("source_version").equals(rs.getString("active_version"))
                                || rs.getObject("file_id") == null || !"READY".equals(rs.getString("file_status"))
                                || rs.getObject("file_deleted_at") != null
                                || !rs.getString("source_version").equals(rs.getString("chunk_version"))) {
                            throw new BusinessException(ErrorCode.NOT_FOUND, "Nguồn này đã được cập nhật hoặc thu hồi.");
                        }
                        if (fileScope == null || !Set.of("SHARED","INTERNAL").contains(fileScope) || (("INTERNAL".equals(fileScope) || rs.getBoolean("file_internal")) && !"ADMIN".equals(rs.getString("user_role")))) {
                            throw new BusinessException(ErrorCode.NOT_FOUND, "Bạn không có quyền mở tài liệu nội bộ này.");
                        }
                    }
                    if ("BHXH".equals(type)) {
                        if (rs.getObject("bhxh_id") == null) throw new BusinessException(ErrorCode.NOT_FOUND, "Nguồn BHXH không còn tồn tại.");
                        BhxhRow live = new BhxhRow(rs.getLong("bhxh_id"),rs.getString("ma_tinh"),rs.getString("ten_tinh"),rs.getString("ma_xa"),rs.getString("ten_xa"),rs.getString("ma_cq"),rs.getString("ten_cq"));
                        if (!fingerprint(live.toString()).equals(rs.getString("source_version"))) throw new BusinessException(ErrorCode.NOT_FOUND, "Nguồn BHXH đã được cập nhật.");
                    }
                    return new SearchResult(type, rs.getString("source_ref"), rs.getString("source_title"), rs.getString("heading_path"),
                            rs.getString("excerpt"), rs.getString("source_version"), rs.getLong("article_id"), rs.getLong("knowledge_source_id"));
                }).optional().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy nguồn tham khảo hoặc bạn không có quyền mở nguồn này."));
    }

    // Upgrade local keyword-only chunks in place. Reindexing the whole source would
    // delete the old chunk IDs and invalidate otherwise current conversation citations.
    @Scheduled(initialDelay = 15000, fixedDelay = 30000)
    public void fillMissingLocalVectors() {
        if (!properties.isRagEnabled() || !"multilingual-e5-small".equals(properties.getEmbeddingModel())
                || !"http://127.0.0.1:18147/v1/embeddings".equals(properties.getEmbeddingEndpoint())) return;
        record Missing(long id, String title, String content) {}
        var pending = db.sql("""
                SELECT c.id,c.title,c.content FROM ai_document_chunks c
                JOIN ai_knowledge_sources s ON s.id=c.knowledge_source_id
                WHERE c.embedding_vector IS NULL AND s.enabled AND s.status='READY'
                  AND s.active_version=c.source_version ORDER BY c.id LIMIT 5
                """).query((r,n) -> new Missing(r.getLong(1), r.getString(2), r.getString(3))).list();
        for (var chunk : pending) {
            try {
                var vector = gateway.embed("passage: " + chunk.title() + " " + chunk.content());
                if (vector.size() != 384) return;
                String json = mapper.writeValueAsString(vector);
                db.sql("""
                        UPDATE ai_document_chunks c SET embedding_model=?,embedding=CAST(? AS jsonb),
                          embedding_vector=CAST(? AS vector)
                        FROM ai_knowledge_sources s WHERE c.id=? AND c.embedding_vector IS NULL
                          AND c.knowledge_source_id=s.id AND s.active_version=c.source_version AND s.enabled AND s.status='READY'
                        """).param(properties.getEmbeddingModel()).param(json).param(json).param(chunk.id()).update();
            } catch (com.accoffice.ai.gateway.AiGatewayException | com.fasterxml.jackson.core.JsonProcessingException ex) {
                return; // Local service is optional. Retry on the next batch.
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.ai.index-poll-ms:5000}")
    public void processNextJob() {
        // Keep the source row as a tombstone. Deleting it would destroy the
        // provenance relation and could make old assistant content visible.
        db.sql("UPDATE ai_knowledge_sources s SET enabled=FALSE, active_version=NULL, status='REVOKED', last_error='SOURCE_DELETED', updated_at=now() WHERE s.source_type='ARTICLE' AND NOT EXISTS (SELECT 1 FROM articles a WHERE a.id=s.source_ref) AND (s.enabled=TRUE OR s.status<>'REVOKED')").update();
        db.sql("UPDATE ai_knowledge_sources s SET enabled=FALSE, active_version=NULL, status='REVOKED', last_error='SOURCE_DELETED', updated_at=now() WHERE s.source_type='FILE' AND NOT EXISTS (SELECT 1 FROM files f WHERE f.id=s.source_ref AND f.scope IN ('SHARED','INTERNAL') AND f.status='READY' AND f.deleted_at IS NULL) AND (s.enabled=TRUE OR s.status<>'REVOKED')").update();
        Job job = claimJob();
        if (job == null) return;
        try { process(job); }
        catch (Exception ex) {
            boolean stale = "STALE_VERSION".equals(ex.getMessage()) || isStale(job);
            db.sql("UPDATE ai_index_jobs j SET status=?, error_code=?, updated_at=now() WHERE j.id=? AND j.status='PROCESSING'")
                    .param(stale ? "CANCELLED" : "FAILED").param(stale ? "STALE_VERSION" : "INDEX_FAILED")
                    .param(job.id()).update();
            db.sql("UPDATE ai_knowledge_sources SET status='FAILED', last_error='INDEX_FAILED', updated_at=now() WHERE id=? AND active_version IS NULL AND enabled=TRUE AND NOT EXISTS (SELECT 1 FROM ai_index_jobs j WHERE j.knowledge_source_id=? AND j.source_version<>? AND j.status IN ('PENDING','PROCESSING'))")
                    .param(job.sourceId()).param(job.sourceId()).param(job.version())
                    .update();
        }
    }

    private Job claimJob() {
        return transactions.execute(status -> {
            var row = db.sql("SELECT j.id, j.knowledge_source_id, s.source_type, s.source_ref, j.source_version FROM ai_index_jobs j JOIN ai_knowledge_sources s ON s.id=j.knowledge_source_id WHERE (j.status IN ('PENDING','FAILED') OR (j.status='PROCESSING' AND j.updated_at < now() - interval '10 minutes')) AND j.attempts < 3 AND s.enabled=TRUE ORDER BY j.created_at LIMIT 1 FOR UPDATE OF j SKIP LOCKED")
                    .query((rs, n) -> new Job(rs.getLong("id"), rs.getLong("knowledge_source_id"), rs.getString("source_type"), rs.getLong("source_ref"), rs.getString("source_version"))).optional();
            if (row.isEmpty()) return null;
            if (isStale(row.get())) {
                db.sql("UPDATE ai_index_jobs SET status='CANCELLED', error_code='STALE_VERSION', updated_at=now() WHERE id=?")
                        .param(row.get().id()).update();
                return null;
            }
            db.sql("UPDATE ai_index_jobs SET status='PROCESSING', attempts=attempts+1, updated_at=now() WHERE id=?").param(row.get().id()).update();
            db.sql("UPDATE ai_knowledge_sources SET status='PROCESSING', updated_at=now() WHERE id=?").param(row.get().sourceId()).update();
            return row.get();
        });
    }

    private void process(Job job) throws Exception {
        String title;
        String body;
        String metadata;
        if ("FILE".equals(job.sourceType())) {
            LibraryFileRow file = findLiveFile(job.sourceRef());
            if (file == null || !job.version().equals(fingerprint(file))) throw new IllegalStateException("STALE_VERSION");
            title = file.name();
            byte[] bytes;
            try (InputStream stream = storage.open(file.minioKey())) {
                bytes = stream.readNBytes(25 * 1024 * 1024);
            }
            body = extractFileText(file.name(), bytes);
            metadata = mapper.writeValueAsString(Map.of("fileId", file.id(), "updatedAt", file.updatedAt()));
        } else {
            Article article = articles.findById(job.sourceRef()).orElseThrow();
            if (!job.version().equals(fingerprint(article))) throw new IllegalStateException("STALE_VERSION");
            title = article.getTitle();
            body = article.getBodyMarkdown();
            metadata = mapper.writeValueAsString(Map.of("articleId", article.getId(), "updatedAt", article.getUpdatedAt().toString()));
        }
        List<Chunk> chunks = chunks(body);
        if (chunks.isEmpty()) throw new IllegalStateException("EMPTY_SOURCE");
        var vectors = new ArrayList<String>(chunks.size());
        boolean embeddingsAvailable = !properties.getEmbeddingModel().isBlank();
        if (embeddingsAvailable) {
            try {
                int dimensions = -1;
                for (Chunk chunk : chunks) {
                    List<Double> vector = gateway.embed("passage: " + title + " " + chunk.text());
                    if(vector.isEmpty()||vector.size()>2_000||(dimensions!=-1&&dimensions!=vector.size())) {
                        embeddingsAvailable=false; vectors.clear(); break;
                    }
                    dimensions=vector.size();
                    vectors.add(mapper.writeValueAsString(vector));
                    db.sql("UPDATE ai_index_jobs SET updated_at=now() WHERE id=? AND status='PROCESSING'").param(job.id()).update();
                }
            } catch (Exception ex) { embeddingsAvailable = false; vectors.clear(); }
        }
        boolean keywordOnly = !embeddingsAvailable;
        String finalTitle = title;
        transactions.executeWithoutResult(tx -> {
            if (isStale(job)) throw new IllegalStateException("STALE_VERSION");
            Boolean enabled = db.sql("SELECT enabled FROM ai_knowledge_sources WHERE id=? AND active_version IS NULL FOR UPDATE")
                    .param(job.sourceId()).query(Boolean.class).optional().orElse(false);
            if (!enabled) throw new IllegalStateException("SOURCE_REVOKED");
            // Detach citations referencing this version's chunks before replacing them (V14 defense-in-depth).
            db.sql("UPDATE ai_message_sources SET chunk_id=NULL WHERE chunk_id IN (SELECT id FROM ai_document_chunks WHERE knowledge_source_id=? AND source_version=?)")
                    .param(job.sourceId()).param(job.version()).update();
            db.sql("DELETE FROM ai_document_chunks WHERE knowledge_source_id=? AND source_version=?").param(job.sourceId()).param(job.version()).update();
            // Keyword-only installs (no pgvector) must not reference embedding_vector in SQL at all.
            String insertSql = keywordOnly ? """
                    INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded,metadata,embedding_model,embedding)
                    VALUES (?,?,?,?,?,?,?,CAST(? AS jsonb),?,CAST(? AS jsonb))
                    """ : """
                    INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded,metadata,embedding_model,embedding,embedding_vector)
                    VALUES (?,?,?,?,?,?,?,CAST(? AS jsonb),?,CAST(? AS jsonb),CAST(? AS vector))
                    """;
            for (int i = 0; i < chunks.size(); i++) {
                Chunk chunk = chunks.get(i);
                String vectorJson = keywordOnly ? null : vectors.get(i);
                var insert = db.sql(insertSql)
                        .param(job.sourceId()).param(job.version()).param(chunk.index()).param(finalTitle).param(chunk.heading())
                        .param(chunk.text()).param(fold(chunk.text() + " " + finalTitle)).param(metadata)
                        .param(keywordOnly ? null : properties.getEmbeddingModel()).param(vectorJson);
                if (!keywordOnly) insert.param(vectorJson);
                insert.update();
            }
            int activated = db.sql("UPDATE ai_knowledge_sources SET title=?, active_version=?, status='READY', chunk_count=?, last_error=?, updated_at=now() WHERE id=? AND enabled=TRUE AND active_version IS NULL")
                    .param(finalTitle).param(job.version()).param(chunks.size()).param(keywordOnly ? "KEYWORD_FALLBACK" : null).param(job.sourceId()).update();
            if (activated == 0) throw new IllegalStateException("SOURCE_REVOKED");
            db.sql("UPDATE ai_index_jobs SET status='READY', error_code=NULL, updated_at=now() WHERE id=?").param(job.id()).update();
        });
    }

    private void enqueueForcePending(long sourceId, String version) {
        // Always sets PENDING — used whenever source state changed: re-enable after REVOKED (chunks deleted),
        // version change, or first enable. A leftover READY job must never suppress re-indexing.
        db.sql("INSERT INTO ai_index_jobs(knowledge_source_id,source_version,status) VALUES (?,?,'PENDING') ON CONFLICT(knowledge_source_id,source_version) DO UPDATE SET status='PENDING', attempts=0, error_code=NULL, updated_at=now()")
                .param(sourceId).param(version).update();
    }

    private boolean isStale(Job job) {
        if ("FILE".equals(job.sourceType())) {
            LibraryFileRow f = findLiveFile(job.sourceRef());
            return f == null || !job.version().equals(fingerprint(f));
        }
        return articles.findById(job.sourceRef()).map(a -> !job.version().equals(fingerprint(a))).orElse(true);
    }

    private void invalidateMessagesForSource(long sourceId) {
        db.sql("UPDATE ai_messages m SET knowledge_invalidated=TRUE, knowledge_invalidated_at=COALESCE(knowledge_invalidated_at,now()) WHERE m.knowledge_dependent=TRUE AND m.id IN (SELECT assistant_message_id FROM ai_message_sources WHERE knowledge_source_id=?)")
                .param(sourceId).update();
    }

    private SourceView source(String sourceType, long sourceRef) {
        return db.sql("SELECT id, source_ref, title, enabled, status, active_version, chunk_count, updated_at, last_error, source_type FROM ai_knowledge_sources WHERE source_type=? AND source_ref=?")
                .param(sourceType).param(sourceRef).query((rs, n) -> new SourceView(rs.getLong("id"), rs.getLong("source_ref"), rs.getString("title"), rs.getBoolean("enabled"), rs.getString("status"), rs.getString("active_version"), rs.getInt("chunk_count"), rs.getObject("updated_at").toString(), rs.getString("last_error"), rs.getString("source_type"))).optional().orElseThrow();
    }

    private static String normalizeType(String raw) {
        if ("FILE".equalsIgnoreCase(raw)) return "FILE";
        if ("ARTICLE".equalsIgnoreCase(raw) || raw == null || raw.isBlank()) return "ARTICLE";
        throw new BusinessException(ErrorCode.INVALID_INPUT, "Loại nguồn kiến thức không hợp lệ.");
    }

    private String resolveSourceTitle(String sourceType, long sourceRef) {
        if ("FILE".equals(sourceType)) {
            LibraryFileRow f = findLiveFile(sourceRef);
            if (f == null) throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp kho tài liệu hợp lệ.");
            return f.name();
        }
        return articles.findById(sourceRef).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy bài hướng dẫn.")).getTitle();
    }

    private String resolveSourceVersion(String sourceType, long sourceRef) {
        if ("FILE".equals(sourceType)) {
            LibraryFileRow f = findLiveFile(sourceRef);
            if (f == null) throw new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy tệp kho tài liệu hợp lệ.");
            return fingerprint(f);
        }
        Article a = articles.findById(sourceRef).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Không tìm thấy bài hướng dẫn."));
        return fingerprint(a);
    }

    private LibraryFileRow findLiveFile(long fileId) {
        return db.sql("SELECT id, name, minio_key, size, current_version, created_at FROM files WHERE id=? AND scope IN ('SHARED','INTERNAL') AND status='READY' AND deleted_at IS NULL")
                .param(fileId)
                .query((rs, n) -> new LibraryFileRow(rs.getLong("id"), rs.getString("name"), rs.getString("minio_key"),
                        rs.getLong("size"), rs.getInt("current_version"), rs.getObject("created_at").toString()))
                .optional().orElse(null);
    }

    private static String fingerprint(LibraryFileRow file) {
        return fingerprint("FILE\u0000" + file.id() + "\u0000" + file.minioKey() + "\u0000" + file.currentVersion() + "\u0000" + file.size());
    }

    private static String extractFileText(String fileName, byte[] bytes) throws Exception {
        String lower = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            try (var doc = Loader.loadPDF(bytes)) {
                return new PDFTextStripper().getText(doc);
            }
        }
        if (lower.endsWith(".docx")) {
            try (var zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                ZipEntry entry;
                while ((entry = zin.getNextEntry()) != null) {
                    if ("word/document.xml".equals(entry.getName())) {
                        String xml = new String(zin.readAllBytes(), StandardCharsets.UTF_8);
                        return xml.replaceAll("</w:p>", "\n").replaceAll("</w:tr>", "\n").replaceAll("<[^>]+>", " ");
                    }
                }
            }
            return "";
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static List<Chunk> chunks(String markdown) {
        String source = markdown == null ? "" : markdown.replaceAll("(?is)<script.*?</script>|<style.*?</style>", " ").replaceAll("(?s)<[^>]+>", " ");
        Matcher matcher = HEADING.matcher(source);
        var sections = new ArrayList<String[]>();
        String currentHeading = "";
        int cursor = 0;
        while (matcher.find()) {
            String before = source.substring(cursor, matcher.start()).strip();
            if (!before.isBlank()) sections.add(new String[]{currentHeading, before});
            currentHeading = matcher.group(2).strip();
            cursor = matcher.end();
        }
        if (cursor < source.length() && !source.substring(cursor).isBlank()) sections.add(new String[]{currentHeading, source.substring(cursor).strip()});
        if (sections.isEmpty() && !source.isBlank()) sections.add(new String[]{"", source.strip()});
        var out = new ArrayList<Chunk>();
        int index = 0;
        for (String[] section : sections) {
            String clean = section[1].replaceAll("\\r", "").replaceAll("[ \\t]+", " ").strip();
            String[] words = clean.split("\\s+");
            int start = 0;
            while (start < words.length) {
                int end = Math.min(words.length, start + 320);
                String text = String.join(" ", java.util.Arrays.copyOfRange(words, start, end));
                if (!section[0].isBlank()) text = section[0] + "\n" + text;
                out.add(new Chunk(index++, section[0], text));
                if (end == words.length) break;
                start = Math.max(start + 1, end - 40);
            }
        }
        return out;
    }

    private static double lexicalScore(String query, String content, String title) {
        String foldedTitle = RagEvidence.canonical(fold(title));
        content = " " + RagEvidence.canonical(content) + " ";
        double score = 0;
        if (content.contains(" " + query + " ")) score += 5;
        if ((" " + foldedTitle + " ").contains(" " + query + " ")) score += 3;
        var tokens = new HashSet<>(List.of(query.split("\\s+")));
        tokens.removeIf(t -> t.length() < 2 || STOP.contains(t));
        if (tokens.isEmpty()) return score;
        int hits = 0;
        String haystack = " " + content + " " + foldedTitle + " ";
        for (String token : tokens) if (haystack.contains(" " + token + " ")) hits++;
        score += ((double) hits / tokens.size()) * 3;
        return score;
    }

    private static void addRanks(Map<Long, Double> ranks, List<Ranked> list) {
        for (int i=0;i<list.size();i++) ranks.merge(list.get(i).candidate().id(), 1.0/(60+i+1), Double::sum);
    }
    public static String fold(String text) {
        return Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ','d').replace('Đ','d').toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }
    public static String fingerprint(Article article) {
        // Exclude updatedAt: DB-generated timestamps may differ in precision between enqueue and job execution,
        // causing STALE_VERSION even when content is unchanged.
        return fingerprint(article.getTitle() + "\u0000" + article.getBodyMarkdown());
    }
    private static String fingerprint(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    private static String firstMatch(String input, String regex) {
        Matcher m = Pattern.compile(regex).matcher(input);
        return m.find() ? m.group() : null;
    }
    private static void addAreaFilter(StringBuilder sql, List<Object> params, String column, String value) {
        if (value == null || value.isBlank()) return;
        String accents = "áàảãạăắằẳẵặâấầẩẫậéèẻẽẹêếềểễệíìỉĩịóòỏõọôốồổỗộơớờởỡợúùủũụưứừửữựýỳỷỹỵđ";
        String normalized = fold(accents);
        String pattern = switch (column) {
            case "ten_xa" -> "^(xa |phuong |thi tran )";
            case "ten_tinh" -> "^(tinh |thanh pho |tp )";
            default -> throw new IllegalArgumentException();
        };
        sql.append(" AND regexp_replace(translate(lower(").append(column)
                .append("), ?, ?), ?, '') = ?");
        params.add(accents);
        params.add(normalized);
        params.add(pattern);
        params.add(value);
    }

    private static String areaAfter(String folded, String keyRegex) {
        Matcher m = Pattern.compile("\\b(?:" + keyRegex + ")\\s+([\\p{L}0-9 ]{2,70}?)(?=\\s+(?:xa|phuong|thi tran|tinh|thanh pho|ma|co quan|bhxh|la|la gi|bao nhieu|tra loi|giup)\\b|[,;?.]|$)").matcher(folded);
        return m.find() ? m.group(1).strip() : null;
    }
    private record SourceState(long id, String activeVersion, boolean enabled) {}
    private record BhxhRow(long id, String provinceCode, String provinceName, String communeCode,
                           String communeName, String agencyCode, String officeName) {}
}
