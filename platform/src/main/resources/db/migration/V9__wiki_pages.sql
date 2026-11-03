CREATE TABLE wiki_pages (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL,
    knowledge_base_id UUID NOT NULL,
    slug VARCHAR(200) NOT NULL,
    title TEXT NOT NULL,
    page_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'published',
    content TEXT NOT NULL DEFAULT '',
    summary TEXT NOT NULL DEFAULT '',
    source_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    out_links JSONB NOT NULL DEFAULT '[]'::jsonb,
    version INTEGER NOT NULL DEFAULT 1,
    last_edit_source VARCHAR(32) NOT NULL DEFAULT 'pipeline',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX wiki_pages_slug_key
    ON wiki_pages (tenant_id, knowledge_base_id, slug)
    WHERE deleted_at IS NULL;

CREATE INDEX wiki_pages_kb_type_idx
    ON wiki_pages (knowledge_base_id, page_type)
    WHERE deleted_at IS NULL;
