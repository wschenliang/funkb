CREATE TABLE mcp_endpoints (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    name VARCHAR(255) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    token_hash VARCHAR(64) NOT NULL,
    token_hint VARCHAR(24) NOT NULL DEFAULT '',
    knowledge_base_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    tools JSONB NOT NULL DEFAULT '[]'::jsonb,
    default_agent_id VARCHAR(64) NOT NULL DEFAULT '',
    rate_limit_per_minute INTEGER NOT NULL DEFAULT 60,
    last_used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX mcp_endpoints_token_idx ON mcp_endpoints (token_hash) WHERE deleted_at IS NULL;
CREATE INDEX mcp_endpoints_tenant_idx ON mcp_endpoints (tenant_id) WHERE deleted_at IS NULL;

CREATE TABLE mcp_ask_turns (
    id BIGSERIAL PRIMARY KEY,
    endpoint_id UUID NOT NULL REFERENCES mcp_endpoints (id),
    session_id UUID NOT NULL,
    role VARCHAR(16) NOT NULL,
    content TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX mcp_ask_turns_session_idx ON mcp_ask_turns (endpoint_id, session_id, id);
