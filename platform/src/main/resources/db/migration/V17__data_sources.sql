CREATE TABLE data_sources (
    id UUID PRIMARY KEY,
    tenant_id BIGINT NOT NULL REFERENCES tenants (id),
    knowledge_base_id UUID NOT NULL REFERENCES knowledge_bases (id),
    name VARCHAR(255) NOT NULL,
    type VARCHAR(64) NOT NULL,
    config JSONB NOT NULL DEFAULT '{}'::jsonb,
    sync_schedule VARCHAR(64) NOT NULL DEFAULT '0 0 */6 * * *',
    sync_mode VARCHAR(32) NOT NULL DEFAULT 'incremental',
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    conflict_strategy VARCHAR(32) NOT NULL DEFAULT 'overwrite',
    sync_deletions BOOLEAN NOT NULL DEFAULT FALSE,
    last_sync_at TIMESTAMPTZ,
    last_sync_result JSONB,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT data_sources_mode_check CHECK (sync_mode IN ('incremental', 'full')),
    CONSTRAINT data_sources_status_check CHECK (status IN ('active', 'paused', 'error')),
    CONSTRAINT data_sources_conflict_check CHECK (conflict_strategy IN ('overwrite', 'skip'))
);

CREATE INDEX data_sources_kb_idx ON data_sources (knowledge_base_id) WHERE deleted_at IS NULL;

CREATE TABLE data_source_sync_logs (
    id UUID PRIMARY KEY,
    data_source_id UUID NOT NULL REFERENCES data_sources (id),
    status VARCHAR(32) NOT NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMPTZ,
    items_total INTEGER NOT NULL DEFAULT 0,
    items_created INTEGER NOT NULL DEFAULT 0,
    items_updated INTEGER NOT NULL DEFAULT 0,
    items_deleted INTEGER NOT NULL DEFAULT 0,
    items_skipped INTEGER NOT NULL DEFAULT 0,
    items_failed INTEGER NOT NULL DEFAULT 0,
    error_message TEXT,
    result JSONB,
    CONSTRAINT data_source_sync_logs_status_check CHECK (status IN ('running', 'success', 'partial', 'failed', 'canceled'))
);

CREATE INDEX data_source_sync_logs_source_idx ON data_source_sync_logs (data_source_id, started_at DESC);
