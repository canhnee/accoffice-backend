-- V14's check requires a live source even though V15 uses ON DELETE SET NULL.
-- Null ARTICLE keys are tombstones, never readable citations.
ALTER TABLE ai_message_sources DROP CONSTRAINT ai_message_sources_check;
ALTER TABLE ai_message_sources ADD CONSTRAINT ai_message_sources_check CHECK (
    source_type='ARTICLE' OR (source_type='BHXH' AND knowledge_source_id IS NULL AND chunk_id IS NULL)
);

CREATE OR REPLACE FUNCTION ai_mark_messages_source_state()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT NEW.enabled OR NEW.status <> 'READY' OR NEW.active_version IS NULL
       OR OLD.active_version IS DISTINCT FROM NEW.active_version THEN
        UPDATE ai_messages m SET knowledge_invalidated=true, knowledge_invalidated_at=now()
        FROM ai_message_sources ms
        WHERE ms.knowledge_source_id=NEW.id AND ms.assistant_message_id=m.id
          AND NOT m.knowledge_invalidated
          AND (NOT NEW.enabled OR NEW.status <> 'READY' OR NEW.active_version IS DISTINCT FROM ms.source_version);
    END IF;
    RETURN NEW;
END $$;

-- Before V16 we cannot reconstruct the exact history window. Chain only answers
-- in the same conversation from its first possible RAG answer onward.
CREATE TEMP TABLE legacy_rag_turns ON COMMIT DROP AS
WITH turns AS (
    SELECT m.*, bool_or(knowledge_dependent OR rag_enabled OR knowledge_invalidated)
        OVER (PARTITION BY conversation_id ORDER BY seq) AS affected
    FROM ai_messages m WHERE role='ASSISTANT'
), marked AS (
    SELECT id, conversation_id, seq, knowledge_invalidated OR
        (rag_enabled AND NOT knowledge_dependent AND NOT EXISTS (
            SELECT 1 FROM ai_message_sources s WHERE s.assistant_message_id=turns.id
        )) AS unsafe
    FROM turns WHERE affected
)
SELECT id, conversation_id, lag(id) OVER w AS previous_id, bool_or(unsafe) OVER w AS invalid
FROM marked WINDOW w AS (PARTITION BY conversation_id ORDER BY seq);

UPDATE ai_messages m
SET knowledge_dependent=true, knowledge_invalidated=t.invalid,
    knowledge_invalidated_at=CASE WHEN t.invalid THEN COALESCE(m.knowledge_invalidated_at,now()) END
FROM legacy_rag_turns t WHERE t.id=m.id;

INSERT INTO ai_message_dependencies(assistant_message_id,dependency_message_id)
SELECT id,previous_id FROM legacy_rag_turns WHERE previous_id IS NOT NULL
ON CONFLICT DO NOTHING;

UPDATE ai_conversations SET summary='', summary_upto_seq=0
WHERE id IN (SELECT conversation_id FROM legacy_rag_turns);
DELETE FROM ai_conversation_summary_dependencies
WHERE conversation_id IN (SELECT conversation_id FROM legacy_rag_turns);

-- Only remove summary links when the invalidated turn was actually summarized.
CREATE OR REPLACE FUNCTION ai_propagate_message_invalidation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.knowledge_invalidated AND NOT OLD.knowledge_invalidated THEN
        IF EXISTS (SELECT 1 FROM ai_message_dependencies d JOIN ai_messages m ON m.id=d.assistant_message_id
                   WHERE d.dependency_message_id=NEW.id AND NOT m.knowledge_invalidated) THEN
            WITH RECURSIVE children(id) AS (
                SELECT assistant_message_id FROM ai_message_dependencies WHERE dependency_message_id=NEW.id
                UNION
                SELECT d.assistant_message_id FROM ai_message_dependencies d JOIN children c ON c.id=d.dependency_message_id
            )
            UPDATE ai_messages SET knowledge_invalidated=true, knowledge_invalidated_at=now()
            WHERE id IN (SELECT id FROM children) AND NOT knowledge_invalidated;
        END IF;
        UPDATE ai_conversations SET summary='', summary_upto_seq=0, updated_at=now()
        WHERE id=NEW.conversation_id AND summary_upto_seq >= NEW.seq;
        IF FOUND THEN
            DELETE FROM ai_conversation_summary_dependencies WHERE conversation_id=NEW.conversation_id;
        END IF;
    END IF;
    RETURN NEW;
END $$;
