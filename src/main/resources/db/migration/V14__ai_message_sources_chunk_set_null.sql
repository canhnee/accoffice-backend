-- Bug 4: ai_message_sources.chunk_id used ON DELETE CASCADE from ai_document_chunks.
-- When a chunk was deleted (revoke or reindex), the citation row was deleted too,
-- so sourceCount() returned 0 and matched currentSources.size()=0: the stale-citation
-- guard never fired and revoked content could reappear in chat history.
--
-- Fix: preserve the citation row and null chunk_id instead.
-- 1) FK becomes ON DELETE SET NULL.
-- 2) The ai_message_sources_check constraint is relaxed: ARTICLE citations may keep
--    a NULL chunk_id (knowledge_source_id stays NOT NULL); BHXH rows are unchanged.
--    Without this, SET NULL itself violates the old CHECK (chunk_id IS NOT NULL).
--
-- Rollback: restore the stricter CHECK ((source_type='ARTICLE' AND knowledge_source_id IS NOT NULL AND chunk_id IS NOT NULL) OR (source_type='BHXH' AND knowledge_source_id IS NULL AND chunk_id IS NULL))
--           after deleting rows with source_type='ARTICLE' AND chunk_id IS NULL,
--           then recreate the chunk FK with ON DELETE CASCADE.

ALTER TABLE ai_message_sources DROP CONSTRAINT IF EXISTS ai_message_sources_check;
ALTER TABLE ai_message_sources ADD CONSTRAINT ai_message_sources_check
    CHECK ((source_type = 'ARTICLE' AND knowledge_source_id IS NOT NULL)
        OR (source_type = 'BHXH' AND knowledge_source_id IS NULL AND chunk_id IS NULL));

ALTER TABLE ai_message_sources DROP CONSTRAINT IF EXISTS ai_message_sources_chunk_id_fkey;
ALTER TABLE ai_message_sources ADD CONSTRAINT ai_message_sources_chunk_id_fkey
    FOREIGN KEY (chunk_id) REFERENCES ai_document_chunks(id) ON DELETE SET NULL;
