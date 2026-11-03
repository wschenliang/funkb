-- 文件夹、标签、父子分块、会话置顶与分叉来源。

ALTER TABLE knowledges ADD COLUMN folder_path TEXT NOT NULL DEFAULT '';

ALTER TABLE chunks ADD COLUMN parent_chunk_id UUID REFERENCES chunks (id) ON DELETE CASCADE;

CREATE INDEX chunks_parent_chunk_id_idx ON chunks (parent_chunk_id);

CREATE TABLE knowledge_tags (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    knowledge_base_id UUID NOT NULL REFERENCES knowledge_bases (id),
    seq_id INTEGER NOT NULL,
    name VARCHAR(64) NOT NULL,
    color VARCHAR(32) NOT NULL DEFAULT '#07c160',
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT knowledge_tags_kb_seq_key UNIQUE (knowledge_base_id, seq_id),
    CONSTRAINT knowledge_tags_kb_name_key UNIQUE (knowledge_base_id, name)
);

CREATE INDEX knowledge_tags_kb_idx ON knowledge_tags (knowledge_base_id);

CREATE TABLE knowledge_tag_links (
    knowledge_id UUID NOT NULL REFERENCES knowledges (id) ON DELETE CASCADE,
    tag_id UUID NOT NULL REFERENCES knowledge_tags (id) ON DELETE CASCADE,
    PRIMARY KEY (knowledge_id, tag_id)
);

ALTER TABLE sessions ADD COLUMN is_pinned BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE sessions ADD COLUMN pinned_at TIMESTAMPTZ;
ALTER TABLE sessions ADD COLUMN parent_session_id UUID;
