-- pgvector is OPTIONAL: apply this migration on any PostgreSQL 16 server.
-- When the vector extension is not installed on the host, the embedding column and
-- index are skipped and retrieval stays on the keyword/full-text path; installing
-- pgvector later and re-running indexing enables semantic search without schema surgery.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'vector') THEN
        CREATE EXTENSION IF NOT EXISTS vector;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        EXECUTE 'ALTER TABLE ai_document_chunks ADD COLUMN IF NOT EXISTS embedding_vector vector';
        EXECUTE 'UPDATE ai_document_chunks SET embedding_vector = embedding::text::vector WHERE embedding IS NOT NULL AND embedding_vector IS NULL';
        EXECUTE 'CREATE INDEX IF NOT EXISTS idx_ai_chunks_vector_model_source ON ai_document_chunks (embedding_model, knowledge_source_id, source_version) WHERE embedding_vector IS NOT NULL';
    END IF;
END $$;
