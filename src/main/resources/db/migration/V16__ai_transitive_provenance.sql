-- Track message-to-message and summary dependencies so revoking a direct
-- source also invalidates answers derived from earlier answers.
CREATE TABLE ai_message_dependencies (
    assistant_message_id UUID NOT NULL REFERENCES ai_messages(id) ON DELETE CASCADE,
    dependency_message_id UUID NOT NULL REFERENCES ai_messages(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (assistant_message_id, dependency_message_id),
    CHECK (assistant_message_id <> dependency_message_id)
);
CREATE INDEX idx_ai_message_dependencies_reverse
    ON ai_message_dependencies(dependency_message_id, assistant_message_id);

CREATE TABLE ai_conversation_summary_dependencies (
    conversation_id UUID NOT NULL REFERENCES ai_conversations(id) ON DELETE CASCADE,
    summary_upto_seq BIGINT NOT NULL,
    dependency_message_id UUID NOT NULL REFERENCES ai_messages(id) ON DELETE CASCADE,
    PRIMARY KEY (conversation_id, summary_upto_seq, dependency_message_id)
);

CREATE OR REPLACE FUNCTION ai_propagate_message_invalidation()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.knowledge_invalidated = TRUE AND OLD.knowledge_invalidated = FALSE THEN
        UPDATE ai_messages m
        SET knowledge_invalidated = TRUE,
            knowledge_invalidated_at = COALESCE(m.knowledge_invalidated_at, now())
        WHERE m.id IN (
            WITH RECURSIVE dependents(id) AS (
                SELECT d.assistant_message_id
                FROM ai_message_dependencies d
                WHERE d.dependency_message_id = NEW.id
                UNION
                SELECT d.assistant_message_id
                FROM ai_message_dependencies d JOIN dependents x ON x.id=d.dependency_message_id
            ) SELECT id FROM dependents
        ) AND m.knowledge_invalidated = FALSE;

        UPDATE ai_conversations c
        SET summary='', summary_upto_seq=0, updated_at=now()
        WHERE c.id=NEW.conversation_id AND c.summary_upto_seq >= NEW.seq;
        DELETE FROM ai_conversation_summary_dependencies
        WHERE conversation_id=NEW.conversation_id;
    END IF;
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS ai_message_provenance_invalidation ON ai_messages;
CREATE TRIGGER ai_message_provenance_invalidation
    AFTER UPDATE OF knowledge_invalidated ON ai_messages
    FOR EACH ROW EXECUTE FUNCTION ai_propagate_message_invalidation();
