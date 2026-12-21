CREATE TABLE ai_document_validity (
    source_id bigint PRIMARY KEY REFERENCES ai_knowledge_sources(id) ON DELETE CASCADE,
    version text NOT NULL,
    family text NOT NULL CHECK (length(trim(family)) BETWEEN 1 AND 80),
    valid_from date NOT NULL,
    valid_until date CHECK (valid_until >= valid_from),
    approved_by bigint REFERENCES users(id) ON DELETE SET NULL,
    approved_at timestamptz NOT NULL DEFAULT now()
);

-- Re-enabling a document must not silently restore approval.
CREATE FUNCTION ai_forget_document_validity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM ai_document_validity WHERE source_id = NEW.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER ai_reset_document_validity AFTER UPDATE ON ai_knowledge_sources
    FOR EACH ROW WHEN (NOT NEW.enabled OR NEW.active_version IS DISTINCT FROM OLD.active_version)
    EXECUTE FUNCTION ai_forget_document_validity();
