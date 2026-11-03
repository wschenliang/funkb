ALTER TABLE messages
    ADD COLUMN agent_steps JSONB NOT NULL DEFAULT '[]';

ALTER TABLE mcp_services
    ADD COLUMN stdio_config JSONB NOT NULL DEFAULT '{}',
    ADD COLUMN env_vars JSONB NOT NULL DEFAULT '{}';

CREATE TABLE mcp_oauth_attempts (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL,
    service_id UUID NOT NULL,
    redirect_uri TEXT NOT NULL,
    frontend_redirect TEXT NOT NULL DEFAULT '/',
    state VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE mcp_oauth_tokens (
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL,
    service_id UUID NOT NULL,
    access_token TEXT NOT NULL,
    refresh_token TEXT NOT NULL DEFAULT '',
    expires_at TIMESTAMPTZ,
    attempt VARCHAR(64) NOT NULL DEFAULT '',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, user_id, service_id)
);
