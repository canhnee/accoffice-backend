ALTER TABLE ai_knowledge_sources DROP CONSTRAINT IF EXISTS ai_knowledge_sources_source_type_check;
ALTER TABLE ai_knowledge_sources ADD CONSTRAINT ai_knowledge_sources_source_type_check
    CHECK (source_type IN ('ARTICLE', 'FILE'));

ALTER TABLE ai_message_sources DROP CONSTRAINT IF EXISTS ai_message_sources_check;
ALTER TABLE ai_message_sources ADD CONSTRAINT ai_message_sources_check CHECK (
    source_type IN ('ARTICLE', 'FILE')
    OR (source_type = 'BHXH' AND knowledge_source_id IS NULL AND chunk_id IS NULL)
);
