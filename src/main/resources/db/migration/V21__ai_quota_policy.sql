ALTER TABLE ai_user_quotas
    ADD COLUMN chat_daily_token_limit BIGINT,
    ADD COLUMN quota_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE ai_user_quotas
    ADD CONSTRAINT chk_ai_user_quota_tokens
    CHECK (chat_daily_token_limit IS NULL OR chat_daily_token_limit >= 0);

ALTER TABLE ai_usage_counters
    ADD COLUMN chat_tokens_used BIGINT NOT NULL DEFAULT 0 CHECK (chat_tokens_used >= 0),
    ADD COLUMN chat_tokens_reserved BIGINT NOT NULL DEFAULT 0 CHECK (chat_tokens_reserved >= 0);

ALTER TABLE ai_usage_logs
    ADD COLUMN token_reserved BIGINT NOT NULL DEFAULT 0 CHECK (token_reserved >= 0),
    ADD COLUMN token_reconciliation_pending BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE ai_quota_policies (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    chat_daily_limit INTEGER NOT NULL CHECK (chat_daily_limit BETWEEN 0 AND 100000),
    ocr_daily_limit INTEGER NOT NULL CHECK (ocr_daily_limit BETWEEN 0 AND 10000),
    chat_daily_token_limit BIGINT CHECK (chat_daily_token_limit IS NULL OR chat_daily_token_limit >= 0),
    chat_source VARCHAR(8) NOT NULL CHECK (chat_source IN ('ENV','DEFAULT')),
    ocr_source VARCHAR(8) NOT NULL CHECK (ocr_source IN ('ENV','DEFAULT')),
    token_source VARCHAR(8) NOT NULL CHECK (token_source IN ('ENV','DEFAULT')),
    version BIGINT NOT NULL DEFAULT 1,
    updated_by BIGINT REFERENCES users(id) ON DELETE SET NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO ai_quota_policies(id, chat_daily_limit, ocr_daily_limit, chat_daily_token_limit,
                              chat_source, ocr_source, token_source)
VALUES (1, 100, 25, NULL, 'ENV', 'ENV', 'ENV');
