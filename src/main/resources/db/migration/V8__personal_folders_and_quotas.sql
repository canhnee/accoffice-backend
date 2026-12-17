-- V8: Personal Folders, Quotas, Upload Sessions, File Versions & Storage Events

CREATE TABLE folders (
    id          BIGSERIAL PRIMARY KEY,
    scope       VARCHAR(20) NOT NULL DEFAULT 'PERSONAL',
    owner_id    BIGINT REFERENCES users(id),
    parent_id   BIGINT,
    name        VARCHAR(255) NOT NULL,
    path        VARCHAR(1000) NOT NULL,
    status      VARCHAR(20) NOT NULL DEFAULT 'READY',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at  TIMESTAMPTZ,
    purge_after TIMESTAMPTZ,
    CONSTRAINT chk_folders_scope CHECK (scope IN ('SHARED', 'INTERNAL', 'PERSONAL')),
    CONSTRAINT chk_folders_owner_scope CHECK (
        (scope = 'PERSONAL' AND owner_id IS NOT NULL)
        OR (scope IN ('SHARED', 'INTERNAL') AND owner_id IS NULL)
    ),
    CONSTRAINT chk_folders_status CHECK (status IN ('READY', 'TRASH', 'PURGING')),
    CONSTRAINT chk_folders_not_self_parent CHECK (parent_id IS NULL OR parent_id <> id),
    CONSTRAINT uq_folders_id_owner UNIQUE (id, owner_id),
    CONSTRAINT fk_folders_parent_owner FOREIGN KEY (parent_id, owner_id) REFERENCES folders(id, owner_id)
);

CREATE UNIQUE INDEX uq_personal_folder_name
    ON folders (owner_id, COALESCE(parent_id, 0), LOWER(name))
    WHERE scope = 'PERSONAL' AND status = 'READY';

CREATE TABLE storage_quotas (
    user_id        BIGINT PRIMARY KEY REFERENCES users(id),
    quota_bytes    BIGINT NOT NULL DEFAULT 10737418240,
    used_bytes     BIGINT NOT NULL DEFAULT 0,
    reserved_bytes BIGINT NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_storage_quotas_non_negative CHECK (
        quota_bytes >= 0 AND used_bytes >= 0 AND reserved_bytes >= 0
    )
);

CREATE TABLE upload_sessions (
    id                UUID PRIMARY KEY,
    user_id           BIGINT NOT NULL REFERENCES users(id),
    active_file_id    BIGINT,
    completed_file_id BIGINT REFERENCES files(id) ON DELETE SET NULL,
    folder_id         BIGINT,
    file_name         VARCHAR(255) NOT NULL,
    mime              VARCHAR(150) NOT NULL,
    staging_key       VARCHAR(500) NOT NULL,
    expected_size     BIGINT NOT NULL,
    retention         VARCHAR(20) NOT NULL DEFAULT 'PERMANENT',
    source_module     VARCHAR(30) NOT NULL DEFAULT 'LIB',
    conflict_policy   VARCHAR(20) NOT NULL DEFAULT 'RENAME',
    idempotency_key   VARCHAR(120),
    status            VARCHAR(20) NOT NULL DEFAULT 'RESERVED',
    expires_at        TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_upload_sessions_size CHECK (expected_size >= 0),
    CONSTRAINT chk_upload_sessions_retention CHECK (retention IN ('PERMANENT', 'TEMPORARY')),
    CONSTRAINT chk_upload_sessions_conflict CHECK (conflict_policy IN ('RENAME', 'FAIL')),
    CONSTRAINT chk_upload_sessions_status CHECK (status IN ('RESERVED', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT chk_upload_sessions_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_upload_sessions_active_file CHECK (
        (status = 'RESERVED' AND active_file_id IS NOT NULL)
        OR (status <> 'RESERVED' AND active_file_id IS NULL)
    ),
    CONSTRAINT fk_upload_sessions_active_owner FOREIGN KEY (active_file_id, user_id) REFERENCES files(id, owner_id)
);

CREATE UNIQUE INDEX uq_upload_sessions_idempotency
    ON upload_sessions (user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX idx_upload_sessions_expiry
    ON upload_sessions (status, expires_at)
    WHERE status = 'RESERVED';

CREATE TABLE storage_events (
    id          BIGSERIAL PRIMARY KEY,
    file_id     BIGINT REFERENCES files(id) ON DELETE SET NULL,
    actor_id    BIGINT REFERENCES users(id),
    event_type  VARCHAR(50) NOT NULL,
    detail_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_storage_events_file
    ON storage_events (file_id, created_at DESC);

CREATE TABLE file_versions (
    id         BIGSERIAL PRIMARY KEY,
    file_id    BIGINT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
    version_no INT NOT NULL,
    minio_key  VARCHAR(500) NOT NULL,
    size       BIGINT NOT NULL,
    sha256     VARCHAR(64),
    created_by BIGINT REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_file_versions_no CHECK (version_no >= 1),
    CONSTRAINT chk_file_versions_size CHECK (size >= 0),
    CONSTRAINT uq_file_versions_file_no UNIQUE (file_id, version_no),
    CONSTRAINT uq_file_versions_id_file UNIQUE (id, file_id)
);

ALTER TABLE files
    ADD COLUMN folder_id BIGINT,
    ADD COLUMN metadata_json JSONB,
    ADD CONSTRAINT fk_files_folder_owner FOREIGN KEY (folder_id, owner_id) REFERENCES folders(id, owner_id);

CREATE UNIQUE INDEX uq_personal_file_name
    ON files (owner_id, COALESCE(folder_id, 0), LOWER(name))
    WHERE scope = 'PERSONAL' AND status IN ('READY', 'TEMPORARY');

CREATE INDEX idx_files_personal_browse
    ON files (owner_id, status, folder_id, name)
    WHERE scope = 'PERSONAL';

CREATE INDEX idx_files_retention
    ON files (status, purge_after, expires_at)
    WHERE status IN ('TEMPORARY', 'TRASH', 'PURGING');

INSERT INTO file_versions (file_id, version_no, minio_key, size, created_by, created_at)
SELECT id, current_version, minio_key, size, created_by, created_at
FROM files
WHERE status IN ('READY', 'TEMPORARY', 'TRASH')
ON CONFLICT (file_id, version_no) DO NOTHING;

INSERT INTO storage_quotas (user_id, quota_bytes, used_bytes, reserved_bytes)
SELECT id, 10737418240, 0, 0
FROM users
ON CONFLICT (user_id) DO NOTHING;

INSERT INTO system_settings (setting_key, value_json)
VALUES ('default_storage_quota_bytes', '10737418240'::jsonb)
ON CONFLICT (setting_key) DO NOTHING;
