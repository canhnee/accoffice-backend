CREATE TABLE ai_user_quotas (
    user_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    chat_daily_limit INTEGER CHECK (chat_daily_limit IS NULL OR chat_daily_limit >= 0),
    ocr_daily_limit INTEGER CHECK (ocr_daily_limit IS NULL OR ocr_daily_limit >= 0),
    updated_by BIGINT REFERENCES users(id) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ai_usage_counters (
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    usage_day DATE NOT NULL,
    chat_used INTEGER NOT NULL DEFAULT 0 CHECK (chat_used >= 0),
    chat_reserved INTEGER NOT NULL DEFAULT 0 CHECK (chat_reserved >= 0),
    ocr_used INTEGER NOT NULL DEFAULT 0 CHECK (ocr_used >= 0),
    ocr_reserved INTEGER NOT NULL DEFAULT 0 CHECK (ocr_reserved >= 0),
    PRIMARY KEY (user_id, usage_day)
);

CREATE TABLE ai_conversations (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(200) NOT NULL,
    summary TEXT NOT NULL DEFAULT '',
    summary_upto_seq BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ
);
CREATE INDEX idx_ai_conversations_owner_updated ON ai_conversations(user_id, updated_at DESC) WHERE deleted_at IS NULL;

CREATE TABLE ai_messages (
    seq BIGSERIAL UNIQUE NOT NULL,
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES ai_conversations(id) ON DELETE CASCADE,
    role VARCHAR(16) NOT NULL CHECK (role IN ('USER','ASSISTANT')),
    content TEXT NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING','STREAMING','COMPLETED','STOPPED','FAILED')),
    rag_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    error_code VARCHAR(40),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);
CREATE INDEX idx_ai_messages_conversation_seq ON ai_messages(conversation_id, seq);

CREATE TABLE ai_knowledge_sources (
    id BIGSERIAL PRIMARY KEY,
    source_type VARCHAR(24) NOT NULL CHECK (source_type IN ('ARTICLE')),
    source_ref BIGINT NOT NULL,
    title VARCHAR(500) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    active_version VARCHAR(64),
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PROCESSING','READY','FAILED','REVOKED')),
    chunk_count INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(200),
    enabled_by BIGINT REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(source_type, source_ref)
);
CREATE INDEX idx_ai_knowledge_enabled ON ai_knowledge_sources(source_type, enabled, status);

CREATE TABLE ai_document_chunks (
    id BIGSERIAL PRIMARY KEY,
    knowledge_source_id BIGINT NOT NULL REFERENCES ai_knowledge_sources(id) ON DELETE CASCADE,
    source_version VARCHAR(64) NOT NULL,
    chunk_index INTEGER NOT NULL,
    title VARCHAR(500) NOT NULL,
    heading_path VARCHAR(1000) NOT NULL DEFAULT '',
    content TEXT NOT NULL,
    content_folded TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    embedding_model VARCHAR(200),
    embedding JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(knowledge_source_id, source_version, chunk_index)
);
CREATE INDEX idx_ai_chunks_active_lookup ON ai_document_chunks(knowledge_source_id, source_version, chunk_index);

CREATE TABLE ai_index_jobs (
    id BIGSERIAL PRIMARY KEY,
    knowledge_source_id BIGINT NOT NULL REFERENCES ai_knowledge_sources(id) ON DELETE CASCADE,
    source_version VARCHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PROCESSING','READY','FAILED','CANCELLED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    error_code VARCHAR(40),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(knowledge_source_id, source_version)
);
CREATE INDEX idx_ai_index_jobs_pending ON ai_index_jobs(status, created_at) WHERE status IN ('PENDING','FAILED');

CREATE TABLE ai_message_sources (
    id BIGSERIAL PRIMARY KEY,
    assistant_message_id UUID NOT NULL REFERENCES ai_messages(id) ON DELETE CASCADE,
    citation_no INTEGER NOT NULL,
    source_type VARCHAR(24) NOT NULL CHECK (source_type IN ('ARTICLE','BHXH')),
    source_ref VARCHAR(160) NOT NULL,
    source_title VARCHAR(500) NOT NULL,
    heading_path VARCHAR(1000) NOT NULL DEFAULT '',
    excerpt TEXT NOT NULL,
    knowledge_source_id BIGINT REFERENCES ai_knowledge_sources(id) ON DELETE CASCADE,
    source_version VARCHAR(64) NOT NULL,
    chunk_id BIGINT REFERENCES ai_document_chunks(id) ON DELETE CASCADE,
    UNIQUE(assistant_message_id, citation_no),
    UNIQUE(assistant_message_id, chunk_id),
    CHECK ((source_type = 'ARTICLE' AND knowledge_source_id IS NOT NULL AND chunk_id IS NOT NULL)
        OR (source_type = 'BHXH' AND knowledge_source_id IS NULL AND chunk_id IS NULL))
);

CREATE TABLE ai_usage_logs (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    request_id UUID NOT NULL,
    message_id UUID REFERENCES ai_messages(id) ON DELETE SET NULL,
    action VARCHAR(12) NOT NULL CHECK (action IN ('CHAT','OCR')),
    status VARCHAR(16) NOT NULL CHECK (status IN ('RESERVED','SUCCEEDED','FAILED','STOPPED')),
    usage_day DATE NOT NULL,
    model VARCHAR(200),
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    error_code VARCHAR(40),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    UNIQUE(user_id, request_id)
);
CREATE INDEX idx_ai_usage_user_created ON ai_usage_logs(user_id, created_at DESC);
CREATE INDEX idx_ai_usage_status_age ON ai_usage_logs(status, created_at) WHERE status = 'RESERVED';

CREATE TABLE ai_message_feedback (
    id BIGSERIAL PRIMARY KEY,
    message_id UUID NOT NULL REFERENCES ai_messages(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    feedback VARCHAR(24) NOT NULL CHECK (feedback IN ('HELPFUL','WRONG_SOURCE','MISSING_STEP')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(message_id, user_id)
);
