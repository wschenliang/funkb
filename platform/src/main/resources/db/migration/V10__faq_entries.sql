CREATE TABLE faq_entries (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    knowledge_base_id UUID NOT NULL REFERENCES knowledge_bases (id),
    knowledge_id UUID NOT NULL REFERENCES knowledges (id),
    chunk_id UUID NOT NULL REFERENCES chunks (id),
    standard_question VARCHAR(500) NOT NULL,
    similar_questions JSONB NOT NULL DEFAULT '[]'::jsonb,
    negative_questions JSONB NOT NULL DEFAULT '[]'::jsonb,
    answers JSONB NOT NULL DEFAULT '[]'::jsonb,
    is_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    is_recommended BOOLEAN NOT NULL DEFAULT FALSE,
    tag_id INTEGER,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX faq_entries_kb_idx ON faq_entries (knowledge_base_id) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX faq_entries_chunk_idx ON faq_entries (chunk_id) WHERE deleted_at IS NULL;
