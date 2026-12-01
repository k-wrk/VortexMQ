-- SPDX-License-Identifier: Apache-2.0
-- VortexMQ Initial Schema (SQLite WAL)

CREATE TABLE IF NOT EXISTS queues (
    name VARCHAR(128) PRIMARY KEY,
    state VARCHAR(16) NOT NULL,
    max_dispatches_per_second DOUBLE NOT NULL,
    max_burst_size INTEGER NOT NULL,
    max_concurrent_dispatches INTEGER NOT NULL,
    max_attempts INTEGER NOT NULL,
    max_retry_duration_ms BIGINT NULL,
    min_backoff_ms BIGINT NOT NULL,
    max_backoff_ms BIGINT NOT NULL,
    max_doublings INTEGER NOT NULL,
    non_retryable_codes_csv TEXT NOT NULL DEFAULT '',
    respect_retry_after BOOLEAN NOT NULL DEFAULT 1,
    cb_enabled BOOLEAN NOT NULL DEFAULT 1,
    cb_failure_threshold INTEGER NOT NULL DEFAULT 5,
    cb_open_duration_ms BIGINT NOT NULL DEFAULT 15000,
    hmac_secret TEXT NULL,
    bearer_token TEXT NULL,
    tombstone_ttl_ms BIGINT NOT NULL,
    dead_letter_webhook_url TEXT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS tasks (
    id VARCHAR(260) PRIMARY KEY,
    queue_name VARCHAR(128) NOT NULL REFERENCES queues(name) ON DELETE CASCADE,
    task_name VARCHAR(128) NOT NULL,
    state VARCHAR(16) NOT NULL,
    http_method VARCHAR(16) NOT NULL,
    target_url TEXT NOT NULL,
    headers_json TEXT NOT NULL,
    body TEXT NULL,
    priority INTEGER NOT NULL DEFAULT 0,
    schedule_time_ms BIGINT NOT NULL,
    dispatch_deadline_ms BIGINT NOT NULL,
    traceparent VARCHAR(64) NOT NULL DEFAULT '00-00000000000000000000000000000001-0000000000000001-01',
    attempt_count INTEGER NOT NULL,
    total_execution_count INTEGER NOT NULL,
    first_attempt_at_ms BIGINT NULL,
    last_attempt_at_ms BIGINT NULL,
    lease_expires_at_ms BIGINT NULL,
    last_error_message TEXT NULL,
    last_status_code INTEGER NULL,
    created_at_ms BIGINT NOT NULL,
    completed_at_ms BIGINT NULL
);

CREATE INDEX IF NOT EXISTS idx_tasks_queue_state_schedule
    ON tasks (queue_name, state, schedule_time_ms, priority);

CREATE INDEX IF NOT EXISTS idx_tasks_state_lease
    ON tasks (state, lease_expires_at_ms);

CREATE INDEX IF NOT EXISTS idx_tasks_state_completed
    ON tasks (state, completed_at_ms);

CREATE TABLE IF NOT EXISTS task_attempts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id VARCHAR(260) NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    queue_name VARCHAR(128) NOT NULL,
    task_name VARCHAR(128) NOT NULL,
    attempt_number INTEGER NOT NULL,
    started_at_ms BIGINT NOT NULL,
    finished_at_ms BIGINT NOT NULL,
    duration_ms BIGINT NOT NULL,
    status_code INTEGER NULL,
    response_snippet TEXT NULL,
    error_type VARCHAR(64) NULL,
    error_message TEXT NULL,
    outcome VARCHAR(32) NOT NULL,
    next_schedule_time_ms BIGINT NULL,
    traceparent VARCHAR(64) NULL
);

CREATE INDEX IF NOT EXISTS idx_attempts_task_id
    ON task_attempts (task_id, attempt_number);

CREATE TABLE IF NOT EXISTS task_tombstones (
    queue_name VARCHAR(128) NOT NULL REFERENCES queues(name) ON DELETE CASCADE,
    task_name VARCHAR(128) NOT NULL,
    created_at_ms BIGINT NOT NULL,
    expires_at_ms BIGINT NOT NULL,
    PRIMARY KEY (queue_name, task_name)
);

CREATE INDEX IF NOT EXISTS idx_tombstones_expires
    ON task_tombstones (expires_at_ms);
