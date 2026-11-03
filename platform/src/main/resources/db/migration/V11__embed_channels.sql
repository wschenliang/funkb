CREATE TABLE embed_channels (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    creator_id UUID REFERENCES users (id),
    agent_id VARCHAR(64) NOT NULL,
    name VARCHAR(255) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    allowed_origins JSONB NOT NULL DEFAULT '[]'::jsonb,
    welcome_message TEXT NOT NULL DEFAULT '',
    rate_limit_per_minute INTEGER NOT NULL DEFAULT 30,
    primary_color VARCHAR(32),
    page_title VARCHAR(255),
    header_title_mode VARCHAR(32) NOT NULL DEFAULT 'channel',
    show_suggested_questions BOOLEAN NOT NULL DEFAULT TRUE,
    widget_position VARCHAR(32) NOT NULL DEFAULT 'bottom-right',
    allow_web_search BOOLEAN NOT NULL DEFAULT FALSE,
    allow_file_upload BOOLEAN NOT NULL DEFAULT FALSE,
    default_locale VARCHAR(16) NOT NULL DEFAULT 'zh-CN',
    knowledge_base_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    publish_token VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX embed_channels_token_idx ON embed_channels (publish_token) WHERE deleted_at IS NULL;
CREATE INDEX embed_channels_tenant_idx ON embed_channels (tenant_id) WHERE deleted_at IS NULL;

CREATE TABLE embed_sessions (
    session_id UUID PRIMARY KEY REFERENCES sessions (id),
    channel_id UUID NOT NULL REFERENCES embed_channels (id),
    sig VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX embed_sessions_channel_idx ON embed_sessions (channel_id);
