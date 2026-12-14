-- VortexMQ v1.0.0: Superadmin sessions, managed API keys, and recurring Cron schedules

CREATE TABLE IF NOT EXISTS admin_sessions (
    token_hash TEXT NOT NULL PRIMARY KEY,
    email TEXT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_admin_sessions_expires
    ON admin_sessions (expires_at_ms);

CREATE TABLE IF NOT EXISTS api_keys (
    id TEXT NOT NULL PRIMARY KEY,
    name TEXT NOT NULL,
    key_prefix TEXT NOT NULL,
    key_hash TEXT NOT NULL UNIQUE,
    scopes TEXT NOT NULL DEFAULT 'tasks:write,queues:read,schedules:write',
    created_at_ms BIGINT NOT NULL,
    revoked_at_ms BIGINT NULL,
    last_used_at_ms BIGINT NULL
);

CREATE INDEX IF NOT EXISTS idx_api_keys_hash
    ON api_keys (key_hash);

CREATE TABLE IF NOT EXISTS schedules (
    name TEXT NOT NULL PRIMARY KEY,
    queue_name TEXT NOT NULL,
    cron_expression TEXT NOT NULL,
    timezone TEXT NOT NULL DEFAULT 'UTC',
    state TEXT NOT NULL DEFAULT 'ACTIVE',
    http_method TEXT NOT NULL,
    target_url TEXT NOT NULL,
    headers_json TEXT NOT NULL DEFAULT '{}',
    body TEXT NULL,
    priority INTEGER NOT NULL DEFAULT 0,
    dispatch_deadline_ms BIGINT NOT NULL DEFAULT 30000,
    next_run_at_ms BIGINT NOT NULL,
    last_run_at_ms BIGINT NULL,
    last_task_id TEXT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    CONSTRAINT fk_schedules_queue FOREIGN KEY (queue_name) REFERENCES queues (name) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_schedules_state_next_run
    ON schedules (state, next_run_at_ms);
