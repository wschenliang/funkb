CREATE TABLE chunks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    knowledge_base_id UUID NOT NULL REFERENCES knowledge_bases (id),
    knowledge_id UUID NOT NULL REFERENCES knowledges (id),
    chunk_type VARCHAR(32) NOT NULL DEFAULT 'text',
    chunk_index INTEGER NOT NULL,
    content TEXT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    is_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chunks_knowledge_index_key UNIQUE (knowledge_id, chunk_index)
);

CREATE INDEX chunks_knowledge_id_idx ON chunks (knowledge_id);
