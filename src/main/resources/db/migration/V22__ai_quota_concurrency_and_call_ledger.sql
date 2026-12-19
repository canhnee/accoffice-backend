ALTER TABLE ai_quota_policies
    ADD CONSTRAINT chk_ai_quota_policy_token_safe_integer
    CHECK (chat_daily_token_limit IS NULL OR chat_daily_token_limit <= 9007199254740991);

ALTER TABLE ai_user_quotas
    ADD CONSTRAINT chk_ai_user_quota_token_safe_integer
    CHECK (chat_daily_token_limit IS NULL OR chat_daily_token_limit <= 9007199254740991);

ALTER TABLE ai_usage_logs
    ADD COLUMN token_overage BIGINT NOT NULL DEFAULT 0 CHECK (token_overage >= 0);

CREATE TABLE ai_token_reservations (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_id UUID NOT NULL,
    usage_day DATE NOT NULL,
    reserved_tokens BIGINT NOT NULL CHECK (reserved_tokens >= 0),
    prompt_tokens BIGINT NOT NULL DEFAULT 0 CHECK (prompt_tokens >= 0),
    completion_tokens BIGINT NOT NULL DEFAULT 0 CHECK (completion_tokens >= 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('RESERVED', 'PENDING', 'RECONCILED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    reconciled_at TIMESTAMPTZ,
    FOREIGN KEY (user_id, request_id) REFERENCES ai_usage_logs(user_id, request_id) ON DELETE CASCADE
);

CREATE INDEX idx_ai_token_reservations_request
    ON ai_token_reservations(user_id, request_id, status);

INSERT INTO ai_token_reservations(id, user_id, request_id, usage_day, reserved_tokens, status, created_at)
SELECT gen_random_uuid(), user_id, request_id, usage_day, token_reserved,
       CASE WHEN token_reconciliation_pending OR status <> 'RESERVED' THEN 'PENDING' ELSE 'RESERVED' END,
       COALESCE(completed_at, created_at)
FROM ai_usage_logs
WHERE token_reserved > 0;
