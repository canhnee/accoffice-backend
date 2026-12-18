-- Keep immutable evidence that an assistant message used RAG. Live citation
-- rows may lose their source/chunk, but must not disappear with it.
ALTER TABLE ai_messages
    ADD COLUMN IF NOT EXISTS knowledge_dependent BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS knowledge_invalidated BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS knowledge_invalidated_at TIMESTAMPTZ;

UPDATE ai_messages m
SET knowledge_dependent = TRUE,
    knowledge_invalidated = EXISTS (
        SELECT 1 FROM ai_message_sources ms
        LEFT JOIN ai_knowledge_sources s ON s.id = ms.knowledge_source_id
        LEFT JOIN ai_document_chunks c ON c.id = ms.chunk_id
        WHERE ms.assistant_message_id = m.id AND ms.source_type = 'ARTICLE'
          AND (s.id IS NULL OR c.id IS NULL OR s.enabled = FALSE OR s.status <> 'READY'
               OR s.active_version IS NULL OR s.active_version <> ms.source_version
               OR c.source_version <> ms.source_version)
    ),
    knowledge_invalidated_at = CASE WHEN EXISTS (
        SELECT 1 FROM ai_message_sources ms
        LEFT JOIN ai_knowledge_sources s ON s.id = ms.knowledge_source_id
        LEFT JOIN ai_document_chunks c ON c.id = ms.chunk_id
        WHERE ms.assistant_message_id = m.id AND ms.source_type = 'ARTICLE'
          AND (s.id IS NULL OR c.id IS NULL OR s.enabled = FALSE OR s.status <> 'READY'
               OR s.active_version IS NULL OR s.active_version <> ms.source_version
               OR c.source_version <> ms.source_version)
    ) THEN now() ELSE NULL END
WHERE EXISTS (SELECT 1 FROM ai_message_sources ms WHERE ms.assistant_message_id = m.id);

ALTER TABLE ai_message_sources DROP CONSTRAINT IF EXISTS ai_message_sources_knowledge_source_id_fkey;
ALTER TABLE ai_message_sources ADD CONSTRAINT ai_message_sources_knowledge_source_id_fkey
    FOREIGN KEY (knowledge_source_id) REFERENCES ai_knowledge_sources(id) ON DELETE SET NULL;

CREATE OR REPLACE FUNCTION ai_mark_messages_source_invalidated()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ai_messages m
    SET knowledge_invalidated = TRUE,
        knowledge_invalidated_at = COALESCE(knowledge_invalidated_at, now())
    WHERE m.id IN (SELECT ms.assistant_message_id FROM ai_message_sources ms WHERE ms.knowledge_source_id = OLD.id)
      AND m.knowledge_dependent = TRUE;
    RETURN OLD;
END $$;

DROP TRIGGER IF EXISTS ai_knowledge_source_tombstone ON ai_knowledge_sources;
CREATE TRIGGER ai_knowledge_source_tombstone
    BEFORE DELETE ON ai_knowledge_sources
    FOR EACH ROW EXECUTE FUNCTION ai_mark_messages_source_invalidated();

CREATE OR REPLACE FUNCTION ai_mark_messages_source_state()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (OLD.enabled IS DISTINCT FROM NEW.enabled)
       OR (OLD.status IS DISTINCT FROM NEW.status)
       OR (OLD.active_version IS DISTINCT FROM NEW.active_version) THEN
        UPDATE ai_messages m
        SET knowledge_invalidated = TRUE,
            knowledge_invalidated_at = COALESCE(knowledge_invalidated_at, now())
        WHERE m.id IN (SELECT ms.assistant_message_id FROM ai_message_sources ms WHERE ms.knowledge_source_id = NEW.id)
          AND m.knowledge_dependent = TRUE
          AND (NEW.enabled = FALSE OR NEW.status <> 'READY' OR NEW.active_version IS NULL);
    END IF;
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS ai_knowledge_source_state_tombstone ON ai_knowledge_sources;
CREATE TRIGGER ai_knowledge_source_state_tombstone
    AFTER UPDATE OF enabled, status, active_version ON ai_knowledge_sources
    FOR EACH ROW EXECUTE FUNCTION ai_mark_messages_source_state();

CREATE OR REPLACE FUNCTION ai_mark_messages_chunk_invalidated()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ai_messages m
    SET knowledge_invalidated = TRUE,
        knowledge_invalidated_at = COALESCE(knowledge_invalidated_at, now())
    WHERE m.id IN (SELECT ms.assistant_message_id FROM ai_message_sources ms WHERE ms.chunk_id = OLD.id)
      AND m.knowledge_dependent = TRUE;
    RETURN OLD;
END $$;

DROP TRIGGER IF EXISTS ai_document_chunk_tombstone ON ai_document_chunks;
CREATE TRIGGER ai_document_chunk_tombstone
    BEFORE DELETE ON ai_document_chunks
    FOR EACH ROW EXECUTE FUNCTION ai_mark_messages_chunk_invalidated();
