-- Existing objects predate two-phase uploads and retain their current visibility.
ALTER TABLE files ADD COLUMN ready boolean NOT NULL DEFAULT true;
CREATE INDEX idx_files_pending ON files(created_at) WHERE NOT ready;
CREATE TABLE library_cleanup (
    object_key varchar(500) PRIMARY KEY,
    remove_after timestamptz NOT NULL
);
