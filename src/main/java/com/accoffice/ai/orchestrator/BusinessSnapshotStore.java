package com.accoffice.ai.orchestrator;

import com.accoffice.ai.chat.ConversationFilterTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * Shared read/write store for conversation-scoped business lookup snapshots (`ai_conversation_results`).
 * Enforces owner + conversation isolation and tracks expiration timestamps.
 */
@Component
public class BusinessSnapshotStore {
    private final JdbcClient db;
    private final ObjectMapper mapper;

    public record Snapshot(
            UUID id,
            String resultType,
            String source,
            String filterJson,
            List<ConversationFilterTool.BusinessRow> rows,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt
    ) {
        public boolean isExpired() {
            return expiresAt != null && expiresAt.isBefore(OffsetDateTime.now());
        }
        public boolean isFiltered() {
            return "BUSINESS_FILTERED".equals(resultType);
        }
        public String scopeLabel() {
            return isFiltered() ? "danh sách đã lọc" : "danh sách gốc";
        }
    }

    public BusinessSnapshotStore(JdbcClient db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public UUID saveSnapshot(
            long userId,
            UUID conversationId,
            String resultType,
            String source,
            Map<String, Object> filterMeta,
            List<ConversationFilterTool.BusinessRow> rows,
            OffsetDateTime expiresAt
    ) {
        UUID id = UUID.randomUUID();
        try {
            String rowsJson = mapper.writeValueAsString(rows);
            String filterJson = mapper.writeValueAsString(filterMeta);
            if (expiresAt == null) {
                db.sql("""
                        INSERT INTO ai_conversation_results(id, conversation_id, user_id, result_type, source, filter_json, rows_json, created_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, clock_timestamp(), clock_timestamp() + interval '24 hours')
                        """)
                        .param(id).param(conversationId).param(userId)
                        .param(resultType).param(source).param(filterJson).param(rowsJson)
                        .update();
            } else {
                db.sql("""
                        INSERT INTO ai_conversation_results(id, conversation_id, user_id, result_type, source, filter_json, rows_json, created_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, clock_timestamp(), ?)
                        """)
                        .param(id).param(conversationId).param(userId)
                        .param(resultType).param(source).param(filterJson).param(rowsJson).param(expiresAt)
                        .update();
            }
            return id;
        } catch (Exception ex) {
            return null;
        }
    }

    public Optional<Snapshot> loadLatest(long userId, UUID conversationId, boolean onlyRoot) {
        String typeClause = onlyRoot
                ? "result_type='BUSINESS_LOOKUP'"
                : "result_type IN ('BUSINESS_LOOKUP','BUSINESS_FILTERED')";
        return db.sql("""
                SELECT id, result_type, source, rows_json::text AS rows_text, filter_json::text AS filter_text, created_at, expires_at
                FROM ai_conversation_results
                WHERE conversation_id=? AND user_id=? AND """ + " " + typeClause + " " + """
                ORDER BY created_at DESC, (result_type='BUSINESS_FILTERED') DESC LIMIT 1
                """)
                .param(conversationId).param(userId)
                .query((rs, n) -> {
                    String rowsText = rs.getString("rows_text");
                    List<ConversationFilterTool.BusinessRow> rows;
                    try {
                        rows = mapper.readValue(rowsText,
                                mapper.getTypeFactory().constructCollectionType(List.class, ConversationFilterTool.BusinessRow.class));
                    } catch (Exception ex) {
                        rows = List.of();
                    }
                    return new Snapshot(
                            rs.getObject("id", UUID.class),
                            rs.getString("result_type"),
                            rs.getString("source"),
                            rs.getString("filter_text"),
                            rows,
                            rs.getObject("created_at", OffsetDateTime.class),
                            rs.getObject("expires_at", OffsetDateTime.class)
                    );
                }).optional();
    }

    public String extractFilterCriteria(Snapshot snapshot) {
        if (snapshot == null || snapshot.filterJson() == null || snapshot.filterJson().isBlank()) return "";
        try {
            var node = mapper.readTree(snapshot.filterJson());
            return node.path("criteria").asText("");
        } catch (Exception ex) {
            return "";
        }
    }
}
