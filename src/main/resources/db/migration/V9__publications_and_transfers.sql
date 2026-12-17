-- V9: Publication Requests (LIB-012) & Transfer Requests/Items (LIB-013)

CREATE TABLE publication_requests (
    id                BIGSERIAL PRIMARY KEY,
    source_file_id    BIGINT,
    source_version_id BIGINT,
    source_file_name  VARCHAR(255) NOT NULL,
    source_version_no INT NOT NULL,
    source_size       BIGINT NOT NULL,
    target_file_id    BIGINT REFERENCES files(id) ON DELETE SET NULL,
    target_section    VARCHAR(50) NOT NULL,
    target_prefix     VARCHAR(300) NOT NULL DEFAULT '',
    target_internal   BOOLEAN NOT NULL DEFAULT FALSE,
    reason            TEXT NOT NULL DEFAULT '',
    decision_reason   TEXT,
    status            VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    requested_by      BIGINT NOT NULL REFERENCES users(id),
    reviewed_by       BIGINT REFERENCES users(id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    reviewed_at       TIMESTAMPTZ,
    CONSTRAINT chk_publication_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    CONSTRAINT chk_publication_target_section CHECK (target_section IN ('phanmem', 'bieumau')),
    CONSTRAINT fk_publication_source_version FOREIGN KEY (source_version_id, source_file_id)
        REFERENCES file_versions(id, file_id) MATCH FULL ON DELETE SET NULL,
    CONSTRAINT chk_publication_pending_source CHECK (
        status <> 'PENDING' OR (source_file_id IS NOT NULL AND source_version_id IS NOT NULL)
    )
);

CREATE INDEX idx_publication_requests_status ON publication_requests (status, created_at DESC);
CREATE INDEX idx_publication_requests_requester ON publication_requests (requested_by, created_at DESC);

CREATE TABLE transfer_requests (
    id           BIGSERIAL PRIMARY KEY,
    from_user_id BIGINT NOT NULL REFERENCES users(id),
    to_user_id   BIGINT NOT NULL REFERENCES users(id),
    initiated_by BIGINT NOT NULL REFERENCES users(id),
    status       VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    reason       TEXT NOT NULL DEFAULT '',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ,
    CONSTRAINT chk_transfer_users_diff CHECK (from_user_id <> to_user_id),
    CONSTRAINT chk_transfer_status CHECK (status IN ('PENDING', 'IN_PROGRESS', 'COMPLETED', 'PARTIAL_FAILED', 'FAILED'))
);

CREATE TABLE transfer_items (
    id             BIGSERIAL PRIMARY KEY,
    transfer_id    BIGINT NOT NULL REFERENCES transfer_requests(id) ON DELETE CASCADE,
    file_id        BIGINT REFERENCES files(id) ON DELETE SET NULL,
    source_version INT NOT NULL DEFAULT 1,
    file_name      VARCHAR(255) NOT NULL,
    file_size      BIGINT NOT NULL,
    relative_path  VARCHAR(1000) NOT NULL DEFAULT '',
    status         VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    error_message  TEXT,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_transfer_item_status CHECK (status IN ('PENDING', 'IN_PROGRESS', 'TRANSFERRED', 'FAILED')),
    CONSTRAINT chk_transfer_item_open_file CHECK (status NOT IN ('PENDING', 'IN_PROGRESS') OR file_id IS NOT NULL)
);

CREATE INDEX idx_transfer_items_transfer ON transfer_items (transfer_id, id);
