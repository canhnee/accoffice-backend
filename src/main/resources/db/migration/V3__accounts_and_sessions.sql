ALTER TABLE users ADD COLUMN email VARCHAR(254);
CREATE UNIQUE INDEX users_name_lower ON users (lower(username));
CREATE UNIQUE INDEX users_email_lower ON users (lower(email));

CREATE TABLE auth_sessions (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX auth_sessions_user ON auth_sessions(user_id);
CREATE INDEX auth_sessions_expiry ON auth_sessions(expires_at);

CREATE TABLE login_attempts (
    login_key VARCHAR(254) NOT NULL,
    ip VARCHAR(64) NOT NULL,
    ts TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX login_attempts_key ON login_attempts(login_key, ts);
CREATE INDEX login_attempts_ip ON login_attempts(ip, ts);
CREATE INDEX login_attempts_ts ON login_attempts(ts);

INSERT INTO system_settings(setting_key, value_json)
VALUES ('legal_entities', '[]') ON CONFLICT DO NOTHING;
