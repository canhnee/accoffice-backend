CREATE TABLE signing_history (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    tool        VARCHAR(60) NOT NULL,
    filename    VARCHAR(255) NOT NULL,
    detail      TEXT NOT NULL DEFAULT '',
    mime        VARCHAR(150) NOT NULL DEFAULT 'application/pdf',
    size        BIGINT NOT NULL DEFAULT 0,
    minio_key   VARCHAR(500),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_signing_history_user_ts ON signing_history(user_id, created_at DESC);
