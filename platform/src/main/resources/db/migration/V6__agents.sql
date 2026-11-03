-- 租户自定义智能体。内置「快速问答 / 智能推理」仍由接口合成，不落库。

CREATE TABLE agents (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    created_by UUID REFERENCES users (id),
    name VARCHAR(255) NOT NULL,
    description TEXT,
    avatar TEXT,
    config JSONB NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX agents_tenant_idx ON agents (tenant_id) WHERE deleted_at IS NULL;
