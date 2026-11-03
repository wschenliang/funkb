CREATE TABLE organization_join_requests (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations (id),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID NOT NULL REFERENCES users (id),
    message TEXT,
    request_type VARCHAR(16) NOT NULL DEFAULT 'join',
    prev_role VARCHAR(32),
    requested_role VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    review_message TEXT,
    reviewed_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_at TIMESTAMPTZ,
    CONSTRAINT organization_join_requests_type_check CHECK (request_type IN ('join', 'upgrade')),
    CONSTRAINT organization_join_requests_role_check CHECK (requested_role IN ('admin', 'editor', 'viewer')),
    CONSTRAINT organization_join_requests_status_check CHECK (status IN ('pending', 'approved', 'rejected'))
);

CREATE UNIQUE INDEX organization_join_requests_pending_key
    ON organization_join_requests (organization_id, tenant_id)
    WHERE status = 'pending';
CREATE INDEX organization_join_requests_org_idx ON organization_join_requests (organization_id, created_at DESC);

CREATE TABLE agent_shares (
    id UUID PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL REFERENCES agents (id),
    organization_id UUID NOT NULL REFERENCES organizations (id),
    permission VARCHAR(32) NOT NULL,
    shared_by_user_id UUID NOT NULL REFERENCES users (id),
    source_tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT agent_shares_permission_check CHECK (permission IN ('admin', 'editor', 'viewer')),
    CONSTRAINT agent_shares_agent_org_key UNIQUE (agent_id, organization_id)
);

CREATE INDEX agent_shares_org_idx ON agent_shares (organization_id);

CREATE TABLE shared_agent_disabled (
    user_id UUID NOT NULL REFERENCES users (id),
    agent_id VARCHAR(64) NOT NULL,
    PRIMARY KEY (user_id, agent_id)
);
