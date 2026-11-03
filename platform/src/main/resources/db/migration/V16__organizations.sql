CREATE TABLE organizations (
    id UUID PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    description TEXT,
    avatar TEXT,
    owner_id UUID NOT NULL REFERENCES users (id),
    owner_tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    invite_code VARCHAR(32),
    invite_code_expires_at TIMESTAMPTZ,
    invite_code_validity_days INTEGER NOT NULL DEFAULT 7,
    require_approval BOOLEAN NOT NULL DEFAULT FALSE,
    searchable BOOLEAN NOT NULL DEFAULT FALSE,
    member_limit INTEGER NOT NULL DEFAULT 50,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX organizations_invite_code_key
    ON organizations (invite_code)
    WHERE deleted_at IS NULL AND invite_code IS NOT NULL;
CREATE INDEX organizations_owner_tenant_idx ON organizations (owner_tenant_id);

CREATE TABLE organization_members (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations (id),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    role VARCHAR(32) NOT NULL,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT organization_members_role_check CHECK (role IN ('admin', 'editor', 'viewer')),
    CONSTRAINT organization_members_org_tenant_key UNIQUE (organization_id, tenant_id)
);

CREATE INDEX organization_members_tenant_idx ON organization_members (tenant_id);

CREATE TABLE knowledge_base_shares (
    id UUID PRIMARY KEY,
    knowledge_base_id UUID NOT NULL REFERENCES knowledge_bases (id),
    organization_id UUID NOT NULL REFERENCES organizations (id),
    permission VARCHAR(32) NOT NULL,
    shared_by_user_id UUID NOT NULL REFERENCES users (id),
    source_tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT knowledge_base_shares_permission_check CHECK (permission IN ('admin', 'editor', 'viewer')),
    CONSTRAINT knowledge_base_shares_kb_org_key UNIQUE (knowledge_base_id, organization_id)
);

CREATE INDEX knowledge_base_shares_org_idx ON knowledge_base_shares (organization_id);
