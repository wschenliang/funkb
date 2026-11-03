-- 租户的网页搜索引擎。密钥放在 parameters 里，列表接口不回传 api_key。

CREATE TABLE web_search_providers (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    name VARCHAR(255) NOT NULL,
    provider VARCHAR(32) NOT NULL,
    description TEXT,
    parameters JSONB NOT NULL DEFAULT '{}',
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX web_search_providers_tenant_idx
    ON web_search_providers (tenant_id)
    WHERE deleted_at IS NULL;
