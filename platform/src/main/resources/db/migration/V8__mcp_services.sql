-- 租户登记的 MCP 服务。内置「本地工具」不落这张表，由接口合成。
-- 工具是否启用、是否要确认，按服务和工具名单独记。

CREATE TABLE mcp_services (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    name VARCHAR(255) NOT NULL,
    description TEXT,
    usage_instructions TEXT,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    transport_type VARCHAR(32) NOT NULL,
    url TEXT,
    headers JSONB NOT NULL DEFAULT '{}',
    auth_config JSONB NOT NULL DEFAULT '{}',
    advanced_config JSONB NOT NULL DEFAULT '{}',
    metadata JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX mcp_services_tenant_idx
    ON mcp_services (tenant_id)
    WHERE deleted_at IS NULL;

CREATE TABLE mcp_tool_policies (
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    service_id VARCHAR(64) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    require_approval BOOLEAN NOT NULL DEFAULT FALSE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, service_id, tool_name)
);
