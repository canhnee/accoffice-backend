-- V10: Invoice Album & Quote Catalog (INV-004)

CREATE TABLE invoice_album_items (
    id                BIGSERIAL PRIMARY KEY,
    provider          VARCHAR(100) NOT NULL,
    group_name        VARCHAR(150) NOT NULL DEFAULT '',
    title             VARCHAR(255) NOT NULL,
    description       TEXT NOT NULL DEFAULT '',
    sample_image_key  VARCHAR(500),
    sample_image_name VARCHAR(255),
    sample_image_mime VARCHAR(100),
    quote_pdf_key     VARCHAR(500),
    quote_pdf_name    VARCHAR(255),
    quote_pdf_size    BIGINT,
    updated_by        BIGINT REFERENCES users(id) ON DELETE SET NULL,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_invoice_album_provider ON invoice_album_items (provider);
CREATE INDEX idx_invoice_album_group ON invoice_album_items (group_name);
CREATE INDEX idx_invoice_album_updated_at ON invoice_album_items (updated_at DESC, id DESC);
