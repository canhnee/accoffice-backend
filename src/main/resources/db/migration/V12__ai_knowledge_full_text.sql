ALTER TABLE ai_document_chunks
    ADD COLUMN search_vector TSVECTOR
    GENERATED ALWAYS AS (to_tsvector('simple', content_folded)) STORED;

CREATE INDEX idx_ai_chunks_search_vector
    ON ai_document_chunks USING GIN (search_vector);
