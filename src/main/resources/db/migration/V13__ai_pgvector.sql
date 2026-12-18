CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE ai_document_chunks
    ADD COLUMN embedding_vector vector;

UPDATE ai_document_chunks
SET embedding_vector = embedding::text::vector
WHERE embedding IS NOT NULL;

CREATE INDEX idx_ai_chunks_vector_model_source
    ON ai_document_chunks (embedding_model, knowledge_source_id, source_version)
    WHERE embedding_vector IS NOT NULL;
