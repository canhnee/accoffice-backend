-- AccOffice Core Accounting Schema (9 tables)

CREATE TABLE users (
    id              BIGSERIAL PRIMARY KEY,
    username        VARCHAR(80) NOT NULL UNIQUE,
    password_hash   VARCHAR(255) NOT NULL,
    full_name       VARCHAR(120) NOT NULL,
    role            VARCHAR(20) NOT NULL DEFAULT 'USER',
    active          BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE templates (
    id              BIGSERIAL PRIMARY KEY,
    name            VARCHAR(200) NOT NULL,
    category        VARCHAR(50) NOT NULL DEFAULT 'CKS_REQUEST',
    provider        VARCHAR(80) NOT NULL DEFAULT '',
    description     TEXT NOT NULL DEFAULT '',
    minio_key       VARCHAR(255) NOT NULL UNIQUE,
    orig_minio_key  VARCHAR(255),
    fields_json     JSONB NOT NULL DEFAULT '[]'::jsonb,
    uses            INTEGER NOT NULL DEFAULT 0,
    created_by      BIGINT REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE files (
    id              BIGSERIAL PRIMARY KEY,
    section         VARCHAR(50) NOT NULL,
    prefix_path     VARCHAR(300) NOT NULL DEFAULT '',
    name            VARCHAR(255) NOT NULL,
    mime            VARCHAR(150) NOT NULL,
    size            BIGINT NOT NULL,
    minio_key       VARCHAR(500) NOT NULL UNIQUE,
    is_internal     BOOLEAN NOT NULL DEFAULT FALSE,
    created_by      BIGINT REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_files_section_prefix ON files(section, prefix_path);

CREATE TABLE articles (
    id              BIGSERIAL PRIMARY KEY,
    title           VARCHAR(200) NOT NULL,
    body_markdown   TEXT NOT NULL DEFAULT '',
    created_by      BIGINT REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE bhxh (
    id              BIGSERIAL PRIMARY KEY,
    ma_tinh         VARCHAR(20),
    ten_tinh        VARCHAR(120) NOT NULL,
    ma_xa           VARCHAR(20),
    ten_xa          VARCHAR(150) NOT NULL,
    ma_cq           VARCHAR(30),
    ten_cq          VARCHAR(200)
);
CREATE INDEX idx_bhxh_tinh ON bhxh(ten_tinh);

CREATE TABLE mst_history (
    id              BIGSERIAL PRIMARY KEY,
    mst             VARCHAR(20) NOT NULL,
    name            VARCHAR(255),
    data_json       JSONB,
    user_id         BIGINT REFERENCES users(id),
    ts              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_mst_history_ts ON mst_history(ts DESC);

CREATE TABLE signing_links (
    id              BIGSERIAL PRIMARY KEY,
    token_hash      VARCHAR(128) NOT NULL UNIQUE,
    file_name       VARCHAR(255) NOT NULL,
    minio_key       VARCHAR(500) NOT NULL,
    signed_minio_key VARCHAR(500),
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    expires_at      TIMESTAMPTZ NOT NULL,
    created_by      BIGINT REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE system_settings (
    setting_key     VARCHAR(100) PRIMARY KEY,
    value_json      JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_by      BIGINT REFERENCES users(id),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE activity_log (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT REFERENCES users(id),
    action          VARCHAR(120) NOT NULL,
    detail          TEXT,
    ip              VARCHAR(64),
    ts              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_activity_log_ts ON activity_log(ts DESC);
