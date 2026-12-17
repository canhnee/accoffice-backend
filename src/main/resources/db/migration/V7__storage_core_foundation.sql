-- V7: Storage Core Foundation (Compatibility Release)
-- Extends files with scope/owner/status/lifecycle, links templates/signing_links/signing_history to files(id),
-- backfills company files & templates only (does NOT migrate signing_history to PERSONAL yet),
-- and installs sync_files_legacy_columns trigger for safe Mốc A rollback.

ALTER TABLE files
    ADD COLUMN scope VARCHAR(20) NOT NULL DEFAULT 'SHARED',
    ADD COLUMN owner_id BIGINT REFERENCES users(id),
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'READY',
    ADD COLUMN current_version INT NOT NULL DEFAULT 1,
    ADD COLUMN source_module VARCHAR(30),
    ADD COLUMN expires_at TIMESTAMPTZ,
    ADD COLUMN deleted_at TIMESTAMPTZ,
    ADD COLUMN purge_after TIMESTAMPTZ;

UPDATE files
SET scope = CASE WHEN is_internal THEN 'INTERNAL' ELSE 'SHARED' END,
    status = CASE WHEN ready THEN 'READY' ELSE 'UPLOADING' END;

ALTER TABLE files
    ADD CONSTRAINT chk_files_size_non_negative CHECK (size >= 0),
    ADD CONSTRAINT chk_files_current_version_positive CHECK (current_version >= 1),
    ADD CONSTRAINT chk_files_scope CHECK (scope IN ('SHARED', 'INTERNAL', 'PERSONAL')),
    ADD CONSTRAINT chk_files_owner_scope CHECK (
        (scope = 'PERSONAL' AND owner_id IS NOT NULL)
        OR (scope IN ('SHARED', 'INTERNAL') AND owner_id IS NULL)
    ),
    ADD CONSTRAINT chk_files_status CHECK (
        status IN ('UPLOADING', 'READY', 'TEMPORARY', 'TRASH', 'PURGING', 'CANCELLED')
    ),
    ADD CONSTRAINT uq_files_id_owner UNIQUE (id, owner_id);

CREATE INDEX idx_files_shared_search
    ON files (section, is_internal, prefix_path, name)
    WHERE ready = TRUE AND scope IN ('SHARED', 'INTERNAL');

ALTER TABLE templates
    ADD COLUMN file_id BIGINT REFERENCES files(id) ON DELETE SET NULL;

ALTER TABLE signing_links
    ADD COLUMN file_id BIGINT REFERENCES files(id) ON DELETE SET NULL;

ALTER TABLE signing_history
    ADD COLUMN file_id BIGINT REFERENCES files(id) ON DELETE SET NULL;

-- Backfill existing templates into files (SHARED, owner_id NULL, source_module = 'DOC')
INSERT INTO files (
    section, prefix_path, name, mime, size, minio_key,
    is_internal, ready, scope, owner_id, status, current_version, source_module, created_by, created_at
)
SELECT
    'templates',
    '',
    CASE
        WHEN LOWER(t.name) LIKE '%.docx' THEN t.name
        ELSE LEFT(t.name, 250) || '.docx'
    END,
    'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    0,
    t.minio_key,
    FALSE,
    TRUE,
    'SHARED',
    NULL,
    'READY',
    1,
    'DOC',
    t.created_by,
    t.created_at
FROM templates t
WHERE t.file_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM files f WHERE f.minio_key = t.minio_key);

UPDATE templates t
SET file_id = f.id
FROM files f
WHERE t.file_id IS NULL
  AND f.minio_key = t.minio_key;

-- Trigger to keep legacy columns (is_internal, ready) and V7+ columns (scope, status) synchronized
-- so pre-V7 rollback writes (before any PERSONAL record exists) produce 0 drift.
CREATE OR REPLACE FUNCTION sync_files_legacy_columns()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.scope = 'PERSONAL' THEN
        NEW.is_internal := TRUE;
        NEW.ready := (NEW.status = 'READY');
        RETURN NEW;
    END IF;

    IF TG_OP = 'INSERT' THEN
        -- Detect legacy pre-V7 insert relying on defaults scope='SHARED', status='READY'
        IF NEW.is_internal = TRUE AND NEW.scope = 'SHARED' THEN
            NEW.scope := 'INTERNAL';
        END IF;
        IF NEW.ready = FALSE AND NEW.status = 'READY' THEN
            NEW.status := 'UPLOADING';
        END IF;

        -- Ensure legacy columns reflect scope/status
        NEW.is_internal := (NEW.scope = 'INTERNAL');
        NEW.ready := (NEW.status = 'READY');
        RETURN NEW;
    END IF;

    -- TG_OP = 'UPDATE'
    IF NEW.scope IS DISTINCT FROM OLD.scope OR NEW.status IS DISTINCT FROM OLD.status THEN
        NEW.is_internal := (NEW.scope = 'INTERNAL');
        NEW.ready := (NEW.status = 'READY');
    ELSIF NEW.is_internal IS DISTINCT FROM OLD.is_internal OR NEW.ready IS DISTINCT FROM OLD.ready THEN
        NEW.scope := CASE WHEN NEW.is_internal THEN 'INTERNAL' ELSE 'SHARED' END;
        NEW.status := CASE WHEN NEW.ready THEN 'READY' ELSE 'UPLOADING' END;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_sync_files_legacy_columns
    BEFORE INSERT OR UPDATE ON files
    FOR EACH ROW
    EXECUTE FUNCTION sync_files_legacy_columns();
