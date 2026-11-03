CREATE TABLE im_channels (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    agent_id VARCHAR(64) NOT NULL,
    platform VARCHAR(32) NOT NULL,
    name VARCHAR(255) NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    mode VARCHAR(32) NOT NULL DEFAULT 'webhook',
    output_mode VARCHAR(32) NOT NULL DEFAULT 'full',
    locale VARCHAR(16) NOT NULL DEFAULT '',
    session_mode VARCHAR(32) NOT NULL DEFAULT 'user',
    knowledge_base_id UUID,
    credentials JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX im_channels_tenant_idx ON im_channels (tenant_id) WHERE deleted_at IS NULL;
