package com.vortexmq.infrastructure.persistence

import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table

/**
 * Tabela de Filas (Queues).
 */
object QueuesTable : Table("queues") {
    val name = varchar("name", 128)
    val state = varchar("state", 16)
    val maxDispatchesPerSecond = double("max_dispatches_per_second")
    val maxBurstSize = integer("max_burst_size")
    val maxConcurrentDispatches = integer("max_concurrent_dispatches")
    val maxAttempts = integer("max_attempts")
    val maxRetryDurationMs = long("max_retry_duration_ms").nullable()
    val minBackoffMs = long("min_backoff_ms")
    val maxBackoffMs = long("max_backoff_ms")
    val maxDoublings = integer("max_doublings")
    val nonRetryableCodesCsv = text("non_retryable_codes_csv").default("")
    val respectRetryAfter = bool("respect_retry_after").default(true)
    val cbEnabled = bool("cb_enabled").default(true)
    val cbFailureThreshold = integer("cb_failure_threshold").default(5)
    val cbOpenDurationMs = long("cb_open_duration_ms").default(15_000L)
    val hmacSecret = text("hmac_secret").nullable()
    val bearerToken = text("bearer_token").nullable()
    val tombstoneTtlMs = long("tombstone_ttl_ms")
    val deadLetterWebhookUrl = text("dead_letter_webhook_url").nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(name)
}

/**
 * Tabela de Tarefas (Tasks).
 * Possui índices compostos em `(queue_name, state, schedule_time_ms, priority)` para seleção O(log N) pelo Dispatcher.
 */
object TasksTable : Table("tasks") {
    val id = varchar("id", 260) // "{queueName}:{taskName}"
    val queueName = varchar("queue_name", 128).references(QueuesTable.name, onDelete = ReferenceOption.CASCADE)
    val taskName = varchar("task_name", 128)
    val state = varchar("state", 16)
    val httpMethod = varchar("http_method", 16)
    val targetUrl = text("target_url")
    val headersJson = text("headers_json")
    val body = text("body").nullable()
    val priority = integer("priority").default(0)
    val scheduleTimeMs = long("schedule_time_ms")
    val dispatchDeadlineMs = long("dispatch_deadline_ms")
    val traceparent = varchar("traceparent", 64).default("00-00000000000000000000000000000001-0000000000000001-01")
    val attemptCount = integer("attempt_count")
    val totalExecutionCount = integer("total_execution_count")
    val firstAttemptAtMs = long("first_attempt_at_ms").nullable()
    val lastAttemptAtMs = long("last_attempt_at_ms").nullable()
    val leaseExpiresAtMs = long("lease_expires_at_ms").nullable()
    val lastErrorMessage = text("last_error_message").nullable()
    val lastStatusCode = integer("last_status_code").nullable()
    val createdAtMs = long("created_at_ms")
    val completedAtMs = long("completed_at_ms").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index("idx_tasks_queue_state_schedule", false, queueName, state, scheduleTimeMs, priority)
        index("idx_tasks_state_lease", false, state, leaseExpiresAtMs)
    }
}

/**
 * Tabela de Histórico de Tentativas (Task Attempts Log).
 */
object TaskAttemptsTable : Table("task_attempts") {
    val id = long("id").autoIncrement()
    val taskId = varchar("task_id", 260).references(TasksTable.id, onDelete = ReferenceOption.CASCADE)
    val queueName = varchar("queue_name", 128)
    val taskName = varchar("task_name", 128)
    val attemptNumber = integer("attempt_number")
    val startedAtMs = long("started_at_ms")
    val finishedAtMs = long("finished_at_ms")
    val durationMs = long("duration_ms")
    val statusCode = integer("status_code").nullable()
    val responseSnippet = text("response_snippet").nullable()
    val errorType = varchar("error_type", 64).nullable()
    val errorMessage = text("error_message").nullable()
    val outcome = varchar("outcome", 32)
    val nextScheduleTimeMs = long("next_schedule_time_ms").nullable()
    val traceparent = varchar("traceparent", 64).nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index("idx_attempts_task_id", false, taskId, attemptNumber)
    }
}

/**
 * Tabela de Tombstones (Lápides de Deduplicação).
 */
object TaskTombstonesTable : Table("task_tombstones") {
    val queueName = varchar("queue_name", 128).references(QueuesTable.name, onDelete = ReferenceOption.CASCADE)
    val taskName = varchar("task_name", 128)
    val createdAtMs = long("created_at_ms")
    val expiresAtMs = long("expires_at_ms")

    override val primaryKey = PrimaryKey(queueName, taskName)

    init {
        index("idx_tombstones_expires", false, expiresAtMs)
    }
}

/**
 * Tabela de sessões de Superadmin do Control Plane (cookie HttpOnly).
 */
object AdminSessionsTable : Table("admin_sessions") {
    val tokenHash = varchar("token_hash", 64)
    val email = varchar("email", 255)
    val createdAtMs = long("created_at_ms")
    val expiresAtMs = long("expires_at_ms")

    override val primaryKey = PrimaryKey(tokenHash)

    init {
        index("idx_admin_sessions_expires", false, expiresAtMs)
    }
}

/**
 * Tabela de API Keys gerenciadas (SHA-256 hash, estilo Keshier).
 */
object ApiKeysTable : Table("api_keys") {
    val id = varchar("id", 64)
    val name = varchar("name", 128)
    val keyPrefix = varchar("key_prefix", 24)
    val keyHash = varchar("key_hash", 64).uniqueIndex()
    val scopes = varchar("scopes", 255).default("tasks:write,queues:read,schedules:write")
    val createdAtMs = long("created_at_ms")
    val revokedAtMs = long("revoked_at_ms").nullable()
    val lastUsedAtMs = long("last_used_at_ms").nullable()

    override val primaryKey = PrimaryKey(id)
}

/**
 * Tabela de agendamentos recorrentes (Cron Schedules).
 */
object SchedulesTable : Table("schedules") {
    val name = varchar("name", 128)
    val queueName = varchar("queue_name", 128).references(QueuesTable.name, onDelete = ReferenceOption.CASCADE)
    val cronExpression = varchar("cron_expression", 128)
    val timezone = varchar("timezone", 64).default("UTC")
    val state = varchar("state", 16).default("ACTIVE")
    val httpMethod = varchar("http_method", 16)
    val targetUrl = text("target_url")
    val headersJson = text("headers_json").default("{}")
    val body = text("body").nullable()
    val priority = integer("priority").default(0)
    val dispatchDeadlineMs = long("dispatch_deadline_ms").default(30_000L)
    val nextRunAtMs = long("next_run_at_ms")
    val lastRunAtMs = long("last_run_at_ms").nullable()
    val lastTaskId = varchar("last_task_id", 260).nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(name)

    init {
        index("idx_schedules_state_next_run", false, state, nextRunAtMs)
    }
}
