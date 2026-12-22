package com.accoffice.ai;

import com.accoffice.ai.chat.AiChatService;
import com.accoffice.ai.rag.AiKnowledgeService;
import com.accoffice.ai.rag.DocumentReviewService;
import com.accoffice.ai.rag.AiPreferences;
import java.time.LocalDate;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.ai.usage.AiQuotaPolicyService;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.security.JwtAuthFilter;
import com.accoffice.library.model.Article;
import com.accoffice.library.repository.ArticleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        // V13 requires pgvector; V15/V16 add immutable and transitive RAG provenance. Set
        // TEST_FLYWAY_TARGET=12 to reproduce the pre-AI schema explicitly.
        "spring.flyway.target=${TEST_FLYWAY_TARGET:26}"
})
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class AiCoreIntegrationTest {
    @Autowired UserRepository users;
    @Autowired JdbcClient db;
    @Autowired AiChatService chat;
    @Autowired AiUsageService usage;
    @Autowired AiQuotaPolicyService quotaPolicy;
    @Autowired AiKnowledgeService knowledge;
    @Autowired ArticleRepository articles;
    private long userA;
    private long userB;
    private long adminId;

    @BeforeEach void createUsers() {
        userA = user("ai_it_a", UserRole.USER);
        userB = user("ai_it_b", UserRole.USER);
        adminId = user("ai_it_admin", UserRole.ADMIN);
    }

    private long user(String name, UserRole role) {
        User user = new User();
        user.setUsername(name + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setEmail(user.getUsername() + "@example.org");
        user.setPasswordHash("test-only-hash");
        user.setRole(role);
        user.setFullName(name);
        return users.saveAndFlush(user).getId();
    }

    @Test void aiMigrationsCreateCoreTablesAndConversationOwnershipIsEnforced() {
        assertEquals("ai_conversations", db.sql("SELECT to_regclass('ai_conversations')::text").query(String.class).single());
        assertEquals("ai_document_chunks", db.sql("SELECT to_regclass('ai_document_chunks')::text").query(String.class).single());
        // V14 migration check (only meaningful on a pgvector DB where Flyway target >= 14)
        boolean v14Applied = db.sql("SELECT EXISTS(SELECT 1 FROM flyway_schema_history WHERE version='14')")
                .query(Boolean.class).single();
        org.junit.jupiter.api.Assumptions.assumeTrue(v14Applied, "Skip: V14 migration not applied (no pgvector DB)");
        String constraint = db.sql("""
                SELECT rc.delete_rule FROM information_schema.referential_constraints rc
                JOIN information_schema.key_column_usage kcu ON kcu.constraint_name=rc.constraint_name
                WHERE rc.constraint_name='ai_message_sources_chunk_id_fkey'
                """).query(String.class).optional().orElse(null);
        assertEquals("SET NULL", constraint, "V14: chunk_id FK must be ON DELETE SET NULL");
        var conversation = chat.create(userA);
        assertEquals(conversation.id(), chat.list(userA, null).get(0).id());
        assertThrows(BusinessException.class, () -> chat.messages(userB, conversation.id()));
        assertThrows(BusinessException.class, () -> chat.rename(userB, conversation.id(), "stolen"));
        assertThrows(BusinessException.class, () -> chat.delete(userB, conversation.id()));
        assertEquals("Renamed", chat.rename(userA, conversation.id(), "Renamed").title());
    }

    @Test void zeroQuotaRejectsReservationForOnlyTheTargetAccount() {
        db.sql("INSERT INTO ai_user_quotas(user_id,enabled,chat_daily_limit) VALUES (?,TRUE,0)").param(userA).update();
        assertThrows(BusinessException.class, () -> usage.reserve(userA, UUID.randomUUID(), null, "CHAT"));
        var reservation = usage.reserve(userB, UUID.randomUUID(), null, "CHAT");
        assertFalse(reservation.duplicate());
        usage.finish(userB, reservation.requestId(), "FAILED", null, 0, 0, "TEST");
    }

    @Test void quotaPolicyDistinguishesNullZeroAndRejectsStaleVersion() {
        var policy = quotaPolicy.policy();
        var preview = quotaPolicy.preview(0, 0, null, Long.toString(policy.version()));
        assertTrue(preview.chatAffected() >= 0);
        var view = quotaPolicy.updateUser(userA, 0L, null, 0L, true, quotaPolicy.effective(userA).version(), true, true, true, true, adminId);
        assertEquals(0L, view.chatLimit());
        assertNull(view.ocrLimit());
        assertEquals(0L, view.tokenLimit());
        assertEquals("USER", view.sources().get("chatDailyLimit"));
        assertEquals("USER", view.sources().get("chatDailyTokenLimit"));
        assertThrows(BusinessException.class, () -> quotaPolicy.updateDefaults(2, 3, 10L, "stale", adminId));
        var updated = quotaPolicy.updateDefaults(2, 3, null, Long.toString(policy.version()), adminId);
        assertEquals(2L, updated.chatLimit());
        assertNull(updated.tokenLimit());
        assertEquals(policy.version() + 1, updated.version());
    }

    @Test void tokenReservationReconcilesActualUsageWithoutDoubleCounting() {
        var view = quotaPolicy.updateUser(userA, null, null, 100L, true, quotaPolicy.effective(userA).version(), false, false, true, true, adminId);
        UUID request = UUID.randomUUID();
        var reservation = usage.reserve(userA, request, null, "CHAT");
        var tokenReservation = usage.reserveModelCall(userA, request, 10, 20);
        usage.reconcileModelCall(userA, request, tokenReservation, 10, 15, true);
        usage.finish(userA, request, "SUCCEEDED", "mock", 10, 15, null);
        var current = usage.usage(userA);
        assertEquals(25L, current.chatTokensUsed());
        assertEquals(0L, current.chatTokensReserved());
        assertEquals(100L, current.chatTokensLimit());
        assertTrue(view.enabled());
        assertFalse(reservation.duplicate());
    }

    @Test void tokenBudgetBlocksBeforeGatewayAndOcrQuotaRemainsIndependent() {
        quotaPolicy.updateUser(userA, 0L, 2L, 10L, true, quotaPolicy.effective(userA).version(), true, true, true, true, adminId);
        UUID request = UUID.randomUUID();
        assertThrows(BusinessException.class, () -> usage.reserve(userA, request, null, "CHAT"));

        UUID ocrRequest = UUID.randomUUID();
        var ocr = usage.reserve(userA, ocrRequest, null, "OCR");
        assertFalse(ocr.duplicate());
        usage.finish(userA, ocrRequest, "FAILED", null, 0, 0, "TEST");

        quotaPolicy.updateUser(userB, null, null, 10L, true, quotaPolicy.effective(userB).version(), false, false, true, true, adminId);
        UUID chatRequest = UUID.randomUUID();
        usage.reserve(userB, chatRequest, null, "CHAT");
        assertThrows(BusinessException.class, () -> usage.reserveModelCall(userB, chatRequest, 100, 10));
        usage.finish(userB, chatRequest, "FAILED", null, 0, 0, "CHAT_TOKEN_LIMIT_REACHED");
    }

    // Bug 1: selectArticle must not throw HTTP 500 — missing enabled column in both SELECTs.
    @Test void selectArticleEnableDisableLifecycle() {
        Article article = new Article();
        article.setTitle("Test Article");
        article.setBodyMarkdown("# Hello\nContent");
        article.setCreatedBy(adminId);
        article = articles.saveAndFlush(article);
        long id = article.getId();

        // Enable: status should become PENDING
        var view = knowledge.selectArticle(id, true, adminId);
        assertEquals("PENDING", view.status(), "Enable should set status=PENDING");
        assertTrue(view.enabled(), "enabled must be TRUE after enabling");

        // Disable: status should become REVOKED
        view = knowledge.selectArticle(id, false, adminId);
        assertEquals("REVOKED", view.status(), "Disable should set status=REVOKED");
        assertFalse(view.enabled(), "enabled must be FALSE after disabling");

        // Re-enable: status must return to PENDING (not stuck at REVOKED or reuse READY job)
        view = knowledge.selectArticle(id, true, adminId);
        assertEquals("PENDING", view.status(), "Re-enable should reset status to PENDING");
        assertTrue(view.enabled(), "enabled must be TRUE after re-enabling");

        // Verify that any READY job for same version was reset to PENDING
        int pendingJobs = db.sql("SELECT COUNT(*) FROM ai_index_jobs j JOIN ai_knowledge_sources s ON s.id=j.knowledge_source_id WHERE s.source_ref=? AND j.status='PENDING'")
                .param(id).query(Integer.class).single();
        assertTrue(pendingJobs > 0, "Re-enable must create/reset a PENDING job");
    }

    // Bug 2: fingerprint must be stable across reads — excludes updatedAt.
    @Test void fingerprintIsStableAcrossReads() {
        Article a1 = new Article();
        a1.setTitle("Same");
        a1.setBodyMarkdown("body");
        a1.setUpdatedAt(OffsetDateTime.now());

        Article a2 = new Article();
        a2.setTitle("Same");
        a2.setBodyMarkdown("body");
        a2.setUpdatedAt(OffsetDateTime.now().plusHours(1)); // different updatedAt

        assertEquals(AiKnowledgeService.fingerprint(a1), AiKnowledgeService.fingerprint(a2),
                "Fingerprints with same title+body but different updatedAt must be equal");

        Article a3 = new Article();
        a3.setTitle("Different");
        a3.setBodyMarkdown("body");
        a3.setUpdatedAt(a1.getUpdatedAt());
        assertNotEquals(AiKnowledgeService.fingerprint(a1), AiKnowledgeService.fingerprint(a3),
                "Different title must produce different fingerprint");
    }

    // Bug 3: revoked source content must not leak into conversation context.
    @Test void revokedSourceHiddenInConversationContext() {
        // Create article, knowledge source (simulated as READY), conversation with sourced message
        Article article = new Article();
        article.setTitle("RAG Article");
        article.setBodyMarkdown("Sensitive content");
        article.setCreatedBy(adminId);
        article = articles.saveAndFlush(article);
        long articleId = article.getId();

        // Insert knowledge source directly as READY
        db.sql("INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,active_version,chunk_count,enabled_by) VALUES ('ARTICLE',?,?,TRUE,'READY','ver1',1,?)")
                .param(articleId).param(article.getTitle()).param(adminId).update();
        long sourceId = db.sql("SELECT id FROM ai_knowledge_sources WHERE source_ref=?").param(articleId).query(Long.class).single();

        // Insert a chunk
        db.sql("INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded) VALUES (?,?,0,?,?,?,?)")
                .param(sourceId).param("ver1").param(article.getTitle()).param("").param("Sensitive content").param("sensitive content").update();
        long chunkId = db.sql("SELECT id FROM ai_document_chunks WHERE knowledge_source_id=? AND source_version='ver1'").param(sourceId).query(Long.class).single();

        // Create conversation and messages
        var conv = chat.create(userA);
        UUID userMsgId = UUID.randomUUID();
        UUID assistantMsgId = UUID.randomUUID();
        db.sql("INSERT INTO ai_messages(id,conversation_id,role,content,status,rag_enabled) VALUES (?,?,'USER','Ask about sensitive','COMPLETED',FALSE)")
                .param(userMsgId).param(conv.id()).update();
        db.sql("INSERT INTO ai_messages(id,conversation_id,role,content,status,rag_enabled) VALUES (?,?,'ASSISTANT','Sensitive answer','COMPLETED',TRUE)")
                .param(assistantMsgId).param(conv.id()).update();
        db.sql("INSERT INTO ai_message_sources(assistant_message_id,citation_no,source_type,source_ref,source_title,heading_path,excerpt,knowledge_source_id,source_version,chunk_id) VALUES (?,1,'ARTICLE',?,?,?,?,?,?,?)")
                .param(assistantMsgId).param(Long.toString(articleId)).param(article.getTitle()).param("").param("Sensitive content").param(sourceId).param("ver1").param(chunkId).update();

        // With source READY: messages must show the original content
        var msgs = chat.messages(userA, conv.id());
        var assistantMsg = msgs.stream().filter(m -> m.id().equals(assistantMsgId)).findFirst().orElseThrow();
        assertEquals("Sensitive answer", assistantMsg.content(), "Active source: content must be visible");

        // Revoke the source
        knowledge.selectArticle(articleId, false, adminId);

        // After revoke: messages must hide the content
        msgs = chat.messages(userA, conv.id());
        assistantMsg = msgs.stream().filter(m -> m.id().equals(assistantMsgId)).findFirst().orElseThrow();
        assertTrue(assistantMsg.content().contains("ẩn") || assistantMsg.content().contains("thu hồi"),
                "Revoked source: content must be replaced with the hidden marker");
        // Content must NOT show the sensitive text
        assertFalse(assistantMsg.content().contains("Sensitive answer"),
                "Sensitive answer must not appear after source is revoked");
    }

    // Bug 4: V14 migration — chunk deletion must set chunk_id NULL, not delete source row.
    // Requires pgvector-enabled PostgreSQL (target=14). Skipped when V14 was not applied.
    @Test void messageSourcePreservedAfterChunkDelete() {
        // Skip when V14 was not applied (no pgvector DB available in this run)
        boolean v14Applied = db.sql("SELECT EXISTS(SELECT 1 FROM flyway_schema_history WHERE version='14')")
                .query(Boolean.class).single();
        org.junit.jupiter.api.Assumptions.assumeTrue(v14Applied, "Skip: V14 migration not applied (no pgvector DB)");

        // Verify constraint is SET NULL
        String deleteRule = db.sql("""
                SELECT rc.delete_rule FROM information_schema.referential_constraints rc
                JOIN information_schema.key_column_usage kcu ON kcu.constraint_name=rc.constraint_name
                WHERE rc.constraint_name='ai_message_sources_chunk_id_fkey'
                """).query(String.class).optional().orElse(null);
        assertEquals("SET NULL", deleteRule, "ai_message_sources.chunk_id FK must be ON DELETE SET NULL");

        // Set up: article, source, chunk, conversation, message with source
        Article article = new Article();
        article.setTitle("Cascade Test Article");
        article.setBodyMarkdown("body content");
        article.setCreatedBy(adminId);
        article = articles.saveAndFlush(article);
        long articleId = article.getId();

        db.sql("INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,active_version,chunk_count,enabled_by) VALUES ('ARTICLE',?,?,TRUE,'READY','v1',1,?)")
                .param(articleId).param(article.getTitle()).param(adminId).update();
        long sourceId = db.sql("SELECT id FROM ai_knowledge_sources WHERE source_ref=?").param(articleId).query(Long.class).single();
        db.sql("INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded) VALUES (?,?,0,?,?,?,?)")
                .param(sourceId).param("v1").param(article.getTitle()).param("").param("body content").param("body content").update();
        long chunkId = db.sql("SELECT id FROM ai_document_chunks WHERE knowledge_source_id=?").param(sourceId).query(Long.class).single();

        var conv = chat.create(userA);
        UUID assistantMsgId = UUID.randomUUID();
        db.sql("INSERT INTO ai_messages(id,conversation_id,role,content,status,rag_enabled) VALUES (?,?,'ASSISTANT','answer','COMPLETED',TRUE)")
                .param(assistantMsgId).param(conv.id()).update();
        db.sql("INSERT INTO ai_message_sources(assistant_message_id,citation_no,source_type,source_ref,source_title,heading_path,excerpt,knowledge_source_id,source_version,chunk_id) VALUES (?,1,'ARTICLE',?,?,?,?,?,?,?)")
                .param(assistantMsgId).param(Long.toString(articleId)).param(article.getTitle()).param("").param("body content").param(sourceId).param("v1").param(chunkId).update();
        db.sql("UPDATE ai_messages SET knowledge_dependent=TRUE WHERE id=?").param(assistantMsgId).update();

        // Delete the chunk (simulates revoke/reindex)
        db.sql("DELETE FROM ai_document_chunks WHERE id=?").param(chunkId).update();

        // Source row must still exist (not CASCADE-deleted)
        int sourceCount = db.sql("SELECT COUNT(*) FROM ai_message_sources WHERE assistant_message_id=?")
                .param(assistantMsgId).query(Integer.class).single();
        assertEquals(1, sourceCount, "Source row must be preserved after chunk deletion (SET NULL, not CASCADE)");

        db.sql("DELETE FROM ai_knowledge_sources WHERE id=?").param(sourceId).update();
        assertTrue(db.sql("SELECT knowledge_source_id IS NULL FROM ai_message_sources WHERE assistant_message_id=?")
                .param(assistantMsgId).query(Boolean.class).single());
        // chunk_id must be NULL now
        Long chunkIdAfter = db.sql("SELECT chunk_id FROM ai_message_sources WHERE assistant_message_id=?")
                .param(assistantMsgId).query(Long.class).optional().orElse(null);
        assertNull(chunkIdAfter, "chunk_id must be NULL after chunk is deleted");
        assertTrue(db.sql("SELECT knowledge_invalidated FROM ai_messages WHERE id=?").param(assistantMsgId).query(Boolean.class).single(),
                "Deleting a cited chunk must leave immutable invalidation evidence");

        // messages() must show stale-citation marker (sourceCount=1 but sources() empty)
        var msgs = chat.messages(userA, conv.id());
        var msg = msgs.stream().filter(m -> m.id().equals(assistantMsgId)).findFirst().orElseThrow();
        assertTrue(msg.content().contains("ẩn") || msg.content().contains("thu hồi"),
                "Stale citation must hide the content");
    }

    // Bug 5: JwtAuthFilter must skip ASYNC dispatch (SSE thread).
    @Test void jwtFilterSkipsAsyncDispatch() throws Exception {
        var filter = new JwtAuthFilter(null); // null provider — shouldNotFilter is checked before it's used
        var asyncRequest = new MockHttpServletRequest();
        asyncRequest.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
        // shouldNotFilter is protected; call via reflection
        var method = filter.getClass().getDeclaredMethod("shouldNotFilter", jakarta.servlet.http.HttpServletRequest.class);
        method.setAccessible(true);
        assertTrue((Boolean) method.invoke(filter, asyncRequest), "Filter must skip ASYNC dispatch");

        var requestDispatch = new MockHttpServletRequest();
        requestDispatch.setDispatcherType(jakarta.servlet.DispatcherType.REQUEST);
        assertFalse((Boolean) method.invoke(filter, requestDispatch), "Filter must NOT skip REQUEST dispatch");

        var errorDispatch = new MockHttpServletRequest();
        errorDispatch.setDispatcherType(jakarta.servlet.DispatcherType.ERROR);
        assertTrue((Boolean) method.invoke(filter, errorDispatch), "Filter must skip ERROR dispatch");
    }

    @Test void fileLookupChecksRoleBeforeReturningChunks() {
        long file = db.sql("""
            INSERT INTO files(section,name,mime,size,minio_key,scope,is_internal)
            VALUES ('internal','report.txt','text/plain',100,'test-ai-key','SHARED',true) RETURNING id
            """).query(Long.class).single();
        long source = db.sql("""
            INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,active_version,chunk_count,enabled_by)
            VALUES ('FILE',?,'report',TRUE,'READY','test-v1',1,?) RETURNING id
            """).param(file).param(adminId).query(Long.class).single();
        db.sql("""
            INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded)
            VALUES (?,'test-v1',0,'report','','privatemarker','privatemarker')
            """).param(source).update();
        assertTrue(knowledge.searchArticles(userA, "privatemarker", 5).isEmpty());
        assertEquals(1, knowledge.searchArticles(adminId, "privatemarker", 5).size());
        db.sql("UPDATE files SET scope='PERSONAL',owner_id=? WHERE id=?").param(userA).param(file).update();
        assertTrue(knowledge.searchArticles(userA, "privatemarker", 5).isEmpty());
        db.sql("UPDATE files SET scope='SHARED',owner_id=NULL WHERE id=?").param(file).update();
        assertEquals(1, knowledge.searchArticles(userA, "privatemarker", 5).size());
        String longText = "Hướng dẫn chung. ".repeat(75) + "Điền mã số thuế tại ô thứ hai.";
        db.sql("UPDATE ai_document_chunks SET content=?, content_folded=? WHERE knowledge_source_id=?")
                .param(longText).param(AiKnowledgeService.fold(longText)).param(source).update();
        var hits = knowledge.searchArticles(userA, "MST", 5);
        assertTrue(hits.stream().anyMatch(h -> h.sourceId() == source && h.excerpt().contains("mã số thuế")));
        db.sql("UPDATE ai_document_chunks SET content='MST 123', content_folded='mst 123' WHERE knowledge_source_id=?")
                .param(source).update();
        assertTrue(knowledge.searchArticles(userA, "mã số thuế", 5).stream().anyMatch(h -> h.sourceId() == source));
        db.sql("UPDATE ai_knowledge_sources SET enabled=false WHERE id=?").param(source).update();
        assertFalse(knowledge.searchArticles(userA, "mã số thuế", 5).stream().anyMatch(h -> h.sourceId() == source));
    }
    @Test void transitiveMessageInvalidationHidesDerivedAnswers() {
        var conv = chat.create(userA);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        db.sql("INSERT INTO ai_messages(id,conversation_id,role,content,status,rag_enabled,knowledge_dependent) VALUES (?,?,'ASSISTANT','PRIMARY_X7','COMPLETED',TRUE,TRUE),(?,?,'ASSISTANT','DERIVED_X7','COMPLETED',FALSE,TRUE),(?,?,'ASSISTANT','THIRD_X7','COMPLETED',FALSE,TRUE)")
                .param(a).param(conv.id()).param(b).param(conv.id()).param(c).param(conv.id()).update();
        db.sql("INSERT INTO ai_message_dependencies(assistant_message_id,dependency_message_id) VALUES (?,?),(?,?)")
                .param(b).param(a).param(c).param(b).update();
        db.sql("UPDATE ai_messages SET knowledge_invalidated=TRUE, knowledge_invalidated_at=now() WHERE id=?").param(a).update();
        assertTrue(db.sql("SELECT knowledge_invalidated FROM ai_messages WHERE id=?").param(b).query(Boolean.class).single());
        assertTrue(db.sql("SELECT knowledge_invalidated FROM ai_messages WHERE id=?").param(c).query(Boolean.class).single());
    }

    @Test void insuranceLookupDisambiguatesVietnameseProvinceAndCommune() {
        db.sql("""
                INSERT INTO bhxh(ma_tinh,ten_tinh,ma_xa,ten_xa,ma_cq,ten_cq) VALUES
                ('01','Hà Nội','01234','An Bình','00993','Test A'),
                ('02','Hải Phòng','04321','An Bình','00555','Test B')
                """).update();
        assertTrue(knowledge.searchBhxh("Mã cơ quan BHXH phường An Bình", 5).isEmpty());
        var hits = knowledge.searchBhxh("Mã cơ quan BHXH phường An Bình thành phố Hà Nội", 5);
        assertEquals(1, hits.size());
        assertTrue(hits.get(0).excerpt().contains("00993"));
    }

    @Test void wave1CatalogRoleAndGuideIntegration() {
        var guide = new Article();
        guide.setTitle("Hướng dẫn Bộ 5 công cụ PDF");
        guide.setBodyMarkdown("## Gộp PDF\nChọn nhiều tệp và kéo thả thứ tự.");
        guide.setCreatedBy(adminId);
        guide = articles.saveAndFlush(guide);

        knowledge.selectArticle(guide.getId(), true, adminId);
        long sourceId = db.sql("SELECT id FROM ai_knowledge_sources WHERE source_type='ARTICLE' AND source_ref=?")
                .param(guide.getId()).query(Long.class).single();
        db.sql("UPDATE ai_knowledge_sources SET status='READY', active_version='v-wave1', chunk_count=1 WHERE id=?")
                .param(sourceId).update();
        db.sql("""
                INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded)
                VALUES (?,'v-wave1',0,'Hướng dẫn Bộ 5 công cụ PDF','Gộp PDF','Chọn nhiều tệp và kéo thả thứ tự.',
                        'huong dan bo 5 cong cu pdf gop pdf chon nhieu tep va keo tha thu tu sign 003')
                """).param(sourceId).update();

        var refsUser = knowledge.searchArticles(userA, "Bộ 5 công cụ PDF SIGN-003", 2);
        assertFalse(refsUser.isEmpty());
        String userNav = com.accoffice.ai.chat.AccOfficeCatalog.renderMatches("Gộp file PDF vào đâu?", false, refsUser);
        assertTrue(userNav.contains("(/signing)"));
        assertTrue(userNav.contains("[1]"));

        String restricted = com.accoffice.ai.chat.AccOfficeCatalog.renderMatches("Tải tệp lên kho chung ở đâu?", false, java.util.List.of());
        assertFalse(restricted.contains("/library?tool=upload"));
        assertTrue(restricted.contains("Quản trị viên"));
    }

    @Test void wave2BusinessFollowUpIsolationAndExpiryAndDeleteCleanup() {
        var conv = chat.create(userA);
        var otherConv = chat.create(userA);
        String rows = """
                [
                  {"mst":"0100000001","name":"Cty HN 1","address":"Ba Đình, Hà Nội","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0100000002","name":"Cty HN 2","address":"Cầu Giấy, TP Hà Nội","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0300000003","name":"Cty HCM 1","address":"Quận 1, TP. Hồ Chí Minh","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0400000004","name":"Cty DN 1","address":"Hải Châu, Đà Nẵng","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0199999999","name":"","address":"","status":"","source":"VietQR","ok":false,"error":"Timeout"}
                ]
                """;
        db.sql("""
                INSERT INTO ai_conversation_results(id,conversation_id,user_id,result_type,source,filter_json,rows_json,expires_at)
                VALUES (?,?,?,'BUSINESS_LOOKUP','VietQR','{}'::jsonb,?::jsonb,now() + interval '24 hours')
                """).param(UUID.randomUUID()).param(conv.id()).param(userA).param(rows).update();

        // Owner sees 1 snapshot in conv, 0 in new conv, and userB sees 0 in conv
        assertEquals(1, db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=? AND user_id=?")
                .param(conv.id()).param(userA).query(Integer.class).single());
        assertEquals(0, db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=? AND user_id=?")
                .param(otherConv.id()).param(userA).query(Integer.class).single());
        assertEquals(0, db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=? AND user_id=?")
                .param(conv.id()).param(userB).query(Integer.class).single());

        // Deleting conversation deletes structured results immediately
        chat.delete(userA, conv.id());
        assertEquals(0, db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=?")
                .param(conv.id()).query(Integer.class).single());
    }

    @Test void wave2ChainedBusinessSubsetOrLocationsAndErrorWithMissingAddress() throws Exception {
        var conv = chat.create(userA);
        String rows = """
                [
                  {"mst":"0100000001","name":"Cty HN 1","address":"Ba Đình, Hà Nội","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0100000002","name":"Cty HN 2","address":"Cầu Giấy, TP Hà Nội","status":"Tạm ngừng","source":"VietQR","ok":true,"error":""},
                  {"mst":"0300000003","name":"Cty HCM 1","address":"Quận 1, TP. Hồ Chí Minh","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0400000004","name":"Cty DN 1","address":"Hải Châu, Đà Nẵng","status":"","source":"VietQR","ok":true,"error":""},
                  {"mst":"0199999999","name":"","address":"","status":"","source":"VietQR","ok":false,"error":"Timeout"}
                ]
                """;
        db.sql("""
                INSERT INTO ai_conversation_results(id,conversation_id,user_id,result_type,source,filter_json,rows_json,expires_at)
                VALUES (?,?,?,'BUSINESS_LOOKUP','VietQR','{}'::jsonb,?::jsonb,now() + interval '24 hours')
                """).param(UUID.randomUUID()).param(conv.id()).param(userA).param(rows).update();

        var target = org.springframework.test.util.AopTestUtils.getTargetObject(chat);
        var filterMethod = AiChatService.class.getDeclaredMethod("filterBusinessResults", long.class, UUID.class, String.class);
        filterMethod.setAccessible(true);

        // OR query: Hà Nội hoặc Đà Nẵng => 3/4
        String orReply = (String) filterMethod.invoke(target, userA, conv.id(), "Công ty nào ở Hà Nội hoặc Đà Nẵng?");
        assertTrue(orReply.contains("**3/4 doanh nghiệp tra thành công**"));

        // Error + location: MUST report missing address metadata, NEVER return successful companies
        String errLocReply = (String) filterMethod.invoke(target, userA, conv.id(), "Trong danh sách gốc công ty nào ở Hà Nội bị lỗi tra cứu?");
        assertTrue(errLocReply.contains("Thiếu dữ liệu để lọc mã lỗi"));
        assertFalse(errLocReply.contains("Cty HN 1"));

        // Chained follow-up: filter Hà Nội (2 rows) -> then filter "đang hoạt động" on THAT subset (1/2, NOT including TP.HCM!)
        String hnReply = (String) filterMethod.invoke(target, userA, conv.id(), "Trong danh sách gốc công ty nào ở Hà Nội?");
        assertTrue(hnReply.contains("**2/4 doanh nghiệp tra thành công**"));
        String chainedReply = (String) filterMethod.invoke(target, userA, conv.id(), "Trong số đó công ty nào đang hoạt động?");
        assertTrue(chainedReply.contains("**1/2 doanh nghiệp tra thành công**"));
        assertTrue(chainedReply.contains("tập kết quả đã lọc trước đó"));
        assertFalse(chainedReply.contains("Cty HCM 1"));

        // Negation on root set: "không ở Hà Nội" => Cty HCM 1 & Cty DN 1 (2/4, NEVER Cty HN 1 or Cty HN 2!)
        String notHnReply = (String) filterMethod.invoke(target, userA, conv.id(), "Trong danh sách gốc công ty nào không ở Hà Nội?");
        assertTrue(notHnReply.contains("**2/4 doanh nghiệp tra thành công**"));
        assertTrue(notHnReply.contains("Cty HCM 1") && notHnReply.contains("Cty DN 1"));
        assertFalse(notHnReply.contains("Cty HN 1"));

        // Combined INCLUDE + EXCLUDE on root set + chained follow-up on the saved subset
        String hnNotHcm = (String) filterMethod.invoke(target, userA, conv.id(), "Trong danh sách gốc công ty nào ở Hà Nội nhưng không ở TP.HCM?");
        assertTrue(hnNotHcm.contains("**2/4 doanh nghiệp tra thành công**"));
        assertTrue(hnNotHcm.contains("Cty HN 1") && hnNotHcm.contains("Cty HN 2"));
        assertFalse(hnNotHcm.contains("Cty DN 1"));
        String hnNotHcmActive = (String) filterMethod.invoke(target, userA, conv.id(), "Trong số đó công ty nào đang hoạt động?");
        assertTrue(hnNotHcmActive.contains("**1/2 doanh nghiệp tra thành công**"));
        assertTrue(hnNotHcmActive.contains("Cty HN 1"));
        assertFalse(hnNotHcmActive.contains("Cty HN 2"));

        // OR + NOT combination
        String orNotHcm = (String) filterMethod.invoke(target, userA, conv.id(), "Trong danh sách gốc công ty nào ở Hà Nội hoặc Đà Nẵng nhưng không ở TP.HCM?");
        assertTrue(orNotHcm.contains("**3/4 doanh nghiệp tra thành công**"));

        // Non-aliased location combined with aliased city in BOTH orders
        var convBn = chat.create(userA);
        String rowsBn = """
                [
                  {"mst":"0100000001","name":"Cty HN 1","address":"Ba Đình, Hà Nội","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0100000002","name":"Cty HN 2","address":"Cầu Giấy, TP Hà Nội","status":"Tạm ngừng","source":"VietQR","ok":true,"error":""},
                  {"mst":"0300000003","name":"Cty BN 1","address":"TP. Bắc Ninh, Bắc Ninh","status":"Đang hoạt động","source":"VietQR","ok":true,"error":""},
                  {"mst":"0400000004","name":"Cty DN 1","address":"Hải Châu, Đà Nẵng","status":"","source":"VietQR","ok":true,"error":""}
                ]
                """;
        db.sql("""
                INSERT INTO ai_conversation_results(id,conversation_id,user_id,result_type,source,filter_json,rows_json,expires_at)
                VALUES (?,?,?,'BUSINESS_LOOKUP','VietQR','{}'::jsonb,?::jsonb,now() + interval '24 hours')
                """).param(UUID.randomUUID()).param(convBn.id()).param(userA).param(rowsBn).update();
        assertTrue(((String) filterMethod.invoke(target, userA, convBn.id(), "Trong danh sách gốc công ty nào ở Bắc Ninh?")).contains("**1/4 doanh nghiệp tra thành công**"));
        String hnOrBnReply = (String) filterMethod.invoke(target, userA, convBn.id(), "Trong danh sách gốc công ty nào ở Hà Nội hoặc Bắc Ninh?");
        assertTrue(hnOrBnReply.contains("**3/4 doanh nghiệp tra thành công**"));
        String bnOrHnReply = (String) filterMethod.invoke(target, userA, convBn.id(), "Trong danh sách gốc công ty nào ở Bắc Ninh hoặc Hà Nội?");
        assertTrue(bnOrHnReply.contains("**3/4 doanh nghiệp tra thành công**"));

        // Unclear exclusion MUST NOT overwrite saved subset
        int beforeBad = db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=?").param(conv.id()).query(Integer.class).single();
        String badReply = (String) filterMethod.invoke(target, userA, conv.id(), "Công ty nào ở Hà Nội ngoại trừ?");
        assertTrue(badReply.contains("chưa hỗ trợ"));
        int afterBad = db.sql("SELECT count(*) FROM ai_conversation_results WHERE conversation_id=?").param(conv.id()).query(Integer.class).single();
        assertEquals(beforeBad, afterBad);
    }

    @Test void wave2PersonalFileStatsFiltersByVietnamDateTypeStatusAndOwner() throws Exception {
        var todayVn = java.time.LocalDate.now(com.accoffice.ai.chat.ConversationFilterTool.VN_ZONE);
        var todayMid = todayVn.atStartOfDay(com.accoffice.ai.chat.ConversationFilterTool.VN_ZONE).plusHours(9).toOffsetDateTime();
        var yesterdayMid = todayVn.minusDays(1).atStartOfDay(com.accoffice.ai.chat.ConversationFilterTool.VN_ZONE).plusHours(12).toOffsetDateTime();

        // 2 saved PDFs today for userA (must count = 2)
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','a1.pdf','application/pdf',10,'w2-k1','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','a2.pdf','application/pdf',10,'w2-k2','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        // 1 PDF yesterday, 1 Word today, 1 temporary PDF today, 1 PDF of userB today
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','a_old.pdf','application/pdf',10,'w2-k3','PERSONAL',?,'READY',?)").param(userA).param(yesterdayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','a_doc.docx','application/vnd.openxmlformats-officedocument.wordprocessingml.document',10,'w2-k4','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','a_tmp.pdf','application/pdf',10,'w2-k5','PERSONAL',?,'TEMPORARY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','b1.pdf','application/pdf',10,'w2-k6','PERSONAL',?,'READY',?)").param(userB).param(todayMid).update();

        var target = org.springframework.test.util.AopTestUtils.getTargetObject(chat);
        var m = AiChatService.class.getDeclaredMethod("personalFileCounts", long.class, String.class);
        m.setAccessible(true);

        // Today all types = 3 (a1.pdf, a2.pdf, a_doc.docx)
        String allTodayReply = (String) m.invoke(target, userA, "Hôm nay tôi đã tải lên bao nhiêu file?");
        assertTrue(allTodayReply.contains("**3 tệp**"));

        // MP4 today = 0 (NOT 3!)
        String mp4Reply = (String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file MP4?");
        assertTrue(mp4Reply.contains("**0 tệp MP4**"));

        // Multi-type: PDF và Word (all dates for userA) = 4 (a1, a2, a_old, a_doc)
        String multiTypeReply = (String) m.invoke(target, userA, "Bao nhiêu file PDF và Word?");
        assertTrue(multiTypeReply.contains("**4 tệp PDF / Word**"));

        // Date range: from yesterday to today = 4 (a1, a2, a_old, a_doc)
        var fmt = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        String rangeQ = "Từ " + todayVn.minusDays(1).format(fmt) + " đến " + todayVn.format(fmt) + " tôi tải bao nhiêu file?";
        String rangeReply = (String) m.invoke(target, userA, rangeQ);
        assertTrue(rangeReply.contains("**4 tệp**"));

        // Invalid date: must report error clearly
        String invalidDateReply = (String) m.invoke(target, userA, "Ngày 31/02/2026 tôi đã tải lên bao nhiêu file?");
        assertTrue(invalidDateReply.contains("31/02/2026"));
        assertTrue(invalidDateReply.contains("không hợp lệ"));

        // Exact extension vs group & INCLUDE+EXCLUDE NOT combinations
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','clip.mov','video/quicktime',10,'w2-mov','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','clip.mp4','video/mp4',10,'w2-mp4','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','pic.png','image/png',10,'w2-png','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        db.sql("INSERT INTO files(section,name,mime,size,minio_key,scope,owner_id,status,created_at) VALUES ('personal','pic.jpg','image/jpeg',10,'w2-jpg','PERSONAL',?,'READY',?)").param(userA).param(todayMid).update();
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file MP4?")).contains("**1 tệp MP4**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file MOV?")).contains("**1 tệp MOV**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file video?")).contains("**2 tệp video**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file JPG?")).contains("**1 tệp JPG/JPEG**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file PNG?")).contains("**1 tệp PNG**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file ảnh?")).contains("**2 tệp ảnh**"));
        // Group INCLUDE + specific extension EXCLUDE
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi có bao nhiêu file ảnh không phải PNG?")).contains("**1 tệp ảnh không phải PNG**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi có bao nhiêu file video không phải MP4?")).contains("**1 tệp video không phải MP4**"));
        // Today saved files for userA: a1.pdf, a2.pdf, a_doc.docx, clip.mov, clip.mp4, pic.png, pic.jpg (7 total; 5 are NOT PDF)
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi tải bao nhiêu file không phải PDF?")).contains("**5 tệp không phải PDF**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi có bao nhiêu file trừ PDF?")).contains("**5 tệp không phải PDF**"));
        // Diacritic collision: "lưu trữ" (trữ) vs "trừ" (exclude) — total PDFs for userA across all dates = 3 (a1, a2, a_old); today = 2; today non-PDF = 5
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi đã lưu trữ bao nhiêu file PDF?")).contains("**2 tệp PDF**"));
        assertTrue(((String) m.invoke(target, userA, "Hôm nay tôi đã lưu trữ bao nhiêu file trừ PDF?")).contains("**5 tệp không phải PDF**"));
    }

    @Autowired DocumentReviewService review;

    private DocumentReviewService.Document approved(String text, LocalDate from, LocalDate until) {
        Article a = new Article();
        a.setTitle("Văn bản " + text);
        a.setBodyMarkdown("# Điều 2\n" + text);
        a.setCreatedBy(adminId);
        articles.saveAndFlush(a);
        String version = AiKnowledgeService.fingerprint(a);
        long id = db.sql("""
                INSERT INTO ai_knowledge_sources(source_type,source_ref,title,enabled,status,active_version,chunk_count,enabled_by)
                VALUES ('ARTICLE',?,?,TRUE,'READY',?,1,?) RETURNING id
                """).param(a.getId()).param(a.getTitle()).param(version).param(adminId).query(Long.class).single();
        db.sql("""
                INSERT INTO ai_document_chunks(knowledge_source_id,source_version,chunk_index,title,heading_path,content,content_folded)
                VALUES (?,?,0,?,'Điều 2',?,?)
                """).param(id).param(version).param(a.getTitle()).param(text).param(AiKnowledgeService.fold(text)).update();
        review.approve(adminId, id, new DocumentReviewService.Approval(version, "TEST-A", from, until));
        assertEquals(from, review.approval(id).validFrom());
        return review.documents(userA, from).stream().filter(d -> d.id()==id).findFirst().orElseThrow();
    }

    @Test void exactClauseConsentDateBoundariesAndRevocation() {
        LocalDate start = LocalDate.of(2026,1,1);
        var old = approved("Bản cũ", start.minusYears(1), start.minusDays(1));
        var current = approved("Bản mới", start, null);
        var query = new DocumentReviewService.Request(current.id(), current.version(), start, "dieu 2", true);
        assertEquals("Bản mới", review.review(userA, query).passages().get(0).content());
        assertEquals("Bản cũ", review.review(userA, new DocumentReviewService.Request(old.id(), old.version(),
                start.minusDays(1), "Điều 2", true)).passages().get(0).content());
        assertThrows(BusinessException.class, () -> review.review(userA,
                new DocumentReviewService.Request(old.id(), old.version(), start, "Điều 2", true)));
        assertThrows(BusinessException.class, () -> review.review(userA,
                new DocumentReviewService.Request(current.id(), current.version(), start, "Điều 2", false)));
        assertTrue(review.review(userA, new DocumentReviewService.Request(current.id(), current.version(),
                start,"Điều 20",true)).passages().isEmpty());
        db.sql("UPDATE ai_knowledge_sources SET enabled=false WHERE id=?").param(current.id()).update();
        assertNull(review.approval(current.id()));
        assertThrows(BusinessException.class, () -> review.review(userA, query));
    }

    @Test void overlappingApprovalsFailClosed() {
        LocalDate date = LocalDate.of(2026,1,1);
        var a = approved("Một",date,null);
        var b = approved("Hai",date,null);
        assertTrue(b.ambiguous());
        assertThrows(BusinessException.class, () -> review.review(userA,
                new DocumentReviewService.Request(a.id(), a.version(), date, "Điều 2", true)));
    }

    @Autowired AiPreferences preferences;

    @Test void excelDefaultOnlyForOptedInAccountAndImplicitFormat() {
        String q = "Xuất kết quả vừa lọc";
        preferences.excel(userA, true);
        assertEquals(q, preferences.exportQuestion(userB,q));
        assertEquals(q+" ra Excel", preferences.exportQuestion(userA,q));
        assertTrue(com.accoffice.ai.orchestrator.AiToolIntentParser.parse(preferences.exportQuestion(userA,q)).isPresent());
        assertEquals(q+" ra PDF", preferences.exportQuestion(userA,q+" ra PDF"));
        preferences.excel(userA, false);
        assertEquals(q, preferences.exportQuestion(userA,q));
    }

    @Test void reminderRequiresVerifiedDateAndOngoingAccess() {
        var now = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        var today = now.toLocalDate();
        var doc = approved("Ngày hết hiệu lực", today,today.plusDays(5));
        var schedule = new AiPreferences.Schedule(doc.version(),doc.validUntil(),today.atStartOfDay());
        assertThrows(BusinessException.class, () -> preferences.schedule(userA,doc.id(),
                new AiPreferences.Schedule(doc.version(),today.plusDays(6),now)));
        preferences.schedule(userA,doc.id(),schedule);
        preferences.cancel(userB,doc.id());
        assertTrue(preferences.settings(userB).reminders().isEmpty());
        assertTrue(preferences.settings(userA).reminders().get(0).due());
        preferences.cancel(userA,doc.id());
        assertTrue(preferences.settings(userA).reminders().isEmpty());
        preferences.schedule(userA,doc.id(),schedule);
        review.approve(adminId, doc.id(),new DocumentReviewService.Approval(doc.version(),doc.family(),today,today.plusDays(6)));
        assertTrue(preferences.settings(userA).reminders().isEmpty());
        preferences.schedule(userA,doc.id(),new AiPreferences.Schedule(doc.version(),today.plusDays(6),now));
        db.sql("UPDATE ai_knowledge_sources SET enabled=false WHERE id=?").param(doc.id()).update();
        assertTrue(preferences.settings(userA).reminders().isEmpty());
    }
}
