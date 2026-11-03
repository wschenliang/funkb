-- 模型配置、会话、消息；知识库补齐前端判定“已初始化”所需字段。

ALTER TABLE knowledge_bases ADD COLUMN summary_model_id VARCHAR(64);
ALTER TABLE knowledge_bases ADD COLUMN is_pinned BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE models (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    name VARCHAR(255) NOT NULL,
    type VARCHAR(32) NOT NULL,
    source VARCHAR(32) NOT NULL DEFAULT 'local',
    description TEXT,
    parameters JSONB NOT NULL DEFAULT '{}',
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT models_type_check CHECK (type IN ('KnowledgeQA', 'Embedding', 'Rerank', 'VLLM', 'ASR')),
    CONSTRAINT models_source_check CHECK (source IN ('local', 'remote'))
);

CREATE INDEX models_tenant_id_idx ON models (tenant_id);

CREATE TABLE sessions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    user_id UUID REFERENCES users (id),
    title VARCHAR(255) NOT NULL DEFAULT '',
    description TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX sessions_tenant_user_idx ON sessions (tenant_id, user_id);

CREATE TABLE messages (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    session_id UUID NOT NULL REFERENCES sessions (id),
    request_id VARCHAR(64) NOT NULL,
    role VARCHAR(16) NOT NULL,
    content TEXT NOT NULL DEFAULT '',
    knowledge_references JSONB NOT NULL DEFAULT '[]',
    is_completed BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT messages_role_check CHECK (role IN ('user', 'assistant', 'system'))
);

CREATE INDEX messages_session_created_idx ON messages (session_id, created_at);
