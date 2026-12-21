-- Wave 3 (AI-002 / D3.1): Temporary confirmation-gated export jobs for chatbot tool workflows.
-- Isolated by (conversation_id, user_id); never persisted to personal/shared library storage.
CREATE TABLE ai_exports (
    id                UUID PRIMARY KEY,
    conversation_id   UUID NOT NULL REFERENCES ai_conversations(id) ON DELETE CASCADE,
    user_id           BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    message_id        UUID REFERENCES ai_messages(id) ON DELETE SET NULL,
    snapshot_id       UUID REFERENCES ai_conversation_results(id) ON DELETE SET NULL,
    export_format     VARCHAR(16) NOT NULL CHECK (export_format IN ('XLSX', 'DOCX', 'PDF')),
    status            VARCHAR(24) NOT NULL CHECK (status IN ('PENDING_CONFIRMATION', 'GENERATING', 'READY', 'CANCELLED', 'FAILED', 'EXPIRED')),
    filename          VARCHAR(255) NOT NULL,
    title             VARCHAR(255) NOT NULL,
    scope_label       VARCHAR(120) NOT NULL,
    filter_criteria   TEXT NOT NULL DEFAULT '',
    source_label      VARCHAR(200) NOT NULL,
    lookup_time_label VARCHAR(64) NOT NULL DEFAULT '',
    row_count         INTEGER NOT NULL DEFAULT 0 CHECK (row_count >= 0),
    error_row_count   INTEGER NOT NULL DEFAULT 0 CHECK (error_row_count >= 0),
    columns_json      JSONB NOT NULL DEFAULT '[]'::jsonb,
    payload_json      JSONB NOT NULL DEFAULT '[]'::jsonb,
    storage_path      VARCHAR(512),
    file_size         BIGINT,
    content_type      VARCHAR(120),
    error_message     TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    confirmed_at      TIMESTAMPTZ,
    expires_at        TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_ai_exports_conversation
    ON ai_exports(conversation_id, user_id, created_at DESC);

CREATE INDEX idx_ai_exports_expiry
    ON ai_exports(status, expires_at)
    WHERE status IN ('PENDING_CONFIRMATION', 'READY');
