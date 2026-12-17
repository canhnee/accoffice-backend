ALTER TABLE auth_sessions
    ADD COLUMN refresh_token_hash VARCHAR(128),
    ADD COLUMN refresh_expires_at TIMESTAMPTZ;

CREATE UNIQUE INDEX auth_sessions_refresh_hash
    ON auth_sessions(refresh_token_hash)
    WHERE refresh_token_hash IS NOT NULL;
