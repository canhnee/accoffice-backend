CREATE TABLE ai_excel_defaults (
    user_id bigint PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE
);

CREATE TABLE ai_document_reminders (
    user_id bigint REFERENCES users(id) ON DELETE CASCADE,
    source_id bigint REFERENCES ai_document_validity(source_id) ON DELETE CASCADE,
    remind_at timestamptz NOT NULL,
    PRIMARY KEY(user_id, source_id)
);

CREATE FUNCTION ai_cancel_changed_deadline() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM ai_document_reminders WHERE source_id=OLD.source_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER ai_cancel_deadline AFTER UPDATE ON ai_document_validity
    FOR EACH ROW WHEN (OLD.valid_until IS DISTINCT FROM NEW.valid_until
        OR OLD.valid_from IS DISTINCT FROM NEW.valid_from OR OLD.family IS DISTINCT FROM NEW.family
        OR OLD.version IS DISTINCT FROM NEW.version)
    EXECUTE FUNCTION ai_cancel_changed_deadline();
