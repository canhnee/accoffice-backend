-- Wave 2 (AI-002 / AI-003): Structured conversation-scoped lookup results for follow-up filtering.
-- Isolated by (conversation_id, user_id); deleted automatically when a conversation is removed.
CREATE TABLE ai_conversation_results (
    id              UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES ai_conversations(id) ON DELETE CASCADE,
    user_id         BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    result_type     VARCHAR(40) NOT NULL,
    source          VARCHAR(80) NOT NULL,
    filter_json     JSONB NOT NULL DEFAULT '{}'::jsonb,
    rows_json       JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_ai_conv_results_lookup
    ON ai_conversation_results(conversation_id, user_id, result_type, created_at DESC);
