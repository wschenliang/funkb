CREATE TABLE memory_configs (
    tenant_id BIGINT PRIMARY KEY REFERENCES tenants (id),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    write_mode VARCHAR(32) NOT NULL DEFAULT 'explicit_only',
    extract_model_id VARCHAR(64) NOT NULL DEFAULT '',
    max_items INT NOT NULL DEFAULT 200,
    extract_delay_seconds INT NOT NULL DEFAULT 90,
    extract_min_interval_seconds INT NOT NULL DEFAULT 300,
    extract_instructions TEXT NOT NULL DEFAULT '',
    interest_threshold INT NOT NULL DEFAULT 3,
    retrieval_conditioning BOOLEAN NOT NULL DEFAULT TRUE,
    embedding_model_id VARCHAR(64) NOT NULL DEFAULT '',
    vector_recall BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE memory_user_settings (
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (tenant_id, user_id)
);

CREATE TABLE memory_items (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    kind VARCHAR(32) NOT NULL,
    content TEXT NOT NULL,
    topic TEXT NOT NULL DEFAULT '',
    importance INT NOT NULL DEFAULT 3,
    origin VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    source_session_id VARCHAR(64) NOT NULL DEFAULT '',
    source_message_id VARCHAR(64) NOT NULL DEFAULT '',
    valid_from TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    invalid_at TIMESTAMPTZ,
    superseded_by UUID,
    last_used_at TIMESTAMPTZ,
    use_count INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT memory_items_kind_check CHECK (kind IN ('profile', 'preference', 'fact', 'task', 'interest')),
    CONSTRAINT memory_items_origin_check CHECK (origin IN ('explicit', 'extracted', 'manual')),
    CONSTRAINT memory_items_status_check CHECK (status IN ('active', 'superseded', 'archived', 'pending'))
);

CREATE INDEX memory_items_owner_idx ON memory_items (tenant_id, user_id, status, updated_at DESC);

CREATE TABLE memory_topics (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    topic TEXT NOT NULL,
    aliases JSONB NOT NULL DEFAULT '[]',
    hits INT NOT NULL DEFAULT 1,
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT memory_topics_owner_topic_key UNIQUE (tenant_id, user_id, topic)
);

CREATE TABLE memory_documents (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    knowledge_id UUID NOT NULL,
    knowledge_base_id UUID NOT NULL,
    title TEXT NOT NULL DEFAULT '',
    hits INT NOT NULL DEFAULT 1,
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT memory_documents_owner_knowledge_key UNIQUE (tenant_id, user_id, knowledge_id)
);

CREATE TABLE memory_rejections (
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    content_hash TEXT NOT NULL,
    PRIMARY KEY (tenant_id, user_id, content_hash)
);
