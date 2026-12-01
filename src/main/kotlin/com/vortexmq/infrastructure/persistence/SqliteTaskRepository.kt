package com.vortexmq.infrastructure.persistence

import com.vortexmq.domain.model.AttemptOutcome
import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.InvalidTaskStateException
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.QueueStats
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.model.TaskState
import com.vortexmq.port.TaskRepository
import com.vortexmq.port.TombstoneInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.JoinType
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.min
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

class SqliteTaskRepository(
    private val database: Database
) : TaskRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override fun createWithTombstone(task: Task, tombstoneTtlMs: Long, nowMs: Long): Task =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val existingTombstone = TaskTombstonesTable.selectAll()
                    .where {
                        (TaskTombstonesTable.queueName eq task.queueName) and
                            (TaskTombstonesTable.taskName eq task.taskName)
                    }
                    .singleOrNull()

                if (existingTombstone != null) {
                    val expiresAt = existingTombstone[TaskTombstonesTable.expiresAtMs]
                    if (expiresAt > nowMs) {
                        throw TaskAlreadyExistsException(task.queueName, task.taskName, expiresAt)
                    } else {
                        TaskTombstonesTable.deleteWhere {
                            (TaskTombstonesTable.queueName eq task.queueName) and
                                (TaskTombstonesTable.taskName eq task.taskName)
                        }
                        TasksTable.deleteWhere { TasksTable.id eq task.id }
                    }
                }

                val existingTask = TasksTable.selectAll()
                    .where { TasksTable.id eq task.id }
                    .singleOrNull()

                if (existingTask != null) {
                    val existingState = TaskState.valueOf(existingTask[TasksTable.state])
                    if (existingState == TaskState.SCHEDULED || existingState == TaskState.DISPATCHING) {
                        throw TaskAlreadyExistsException(task.queueName, task.taskName, nowMs + tombstoneTtlMs)
                    } else {
                        TasksTable.deleteWhere { TasksTable.id eq task.id }
                    }
                }

                val expiresAtMs = nowMs + tombstoneTtlMs
                TaskTombstonesTable.insert {
                    it[queueName] = task.queueName
                    it[taskName] = task.taskName
                    it[createdAtMs] = nowMs
                    it[TaskTombstonesTable.expiresAtMs] = expiresAtMs
                }

                TasksTable.insert {
                    it[id] = task.id
                    it[queueName] = task.queueName
                    it[taskName] = task.taskName
                    it[state] = task.state.name
                    it[httpMethod] = task.httpRequest.method.name
                    it[targetUrl] = task.httpRequest.url
                    it[headersJson] = json.encodeToString(task.httpRequest.headers)
                    it[body] = task.httpRequest.body
                    it[priority] = task.priority
                    it[scheduleTimeMs] = task.scheduleTimeMs
                    it[dispatchDeadlineMs] = task.dispatchDeadlineMs
                    it[traceparent] = task.traceparent
                    it[attemptCount] = task.attemptCount
                    it[totalExecutionCount] = task.totalExecutionCount
                    it[firstAttemptAtMs] = task.firstAttemptAtMs
                    it[lastAttemptAtMs] = task.lastAttemptAtMs
                    it[leaseExpiresAtMs] = task.leaseExpiresAtMs
                    it[lastErrorMessage] = task.lastErrorMessage
                    it[lastStatusCode] = task.lastStatusCode
                    it[createdAtMs] = task.createdAtMs
                    it[completedAtMs] = task.completedAtMs
                }

                task
            }
        }

    override fun findByQueueAndName(queueName: String, taskName: String): Task? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val id = Task.buildId(queueName, taskName)
            TasksTable.selectAll()
                .where { TasksTable.id eq id }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun findByQueue(queueName: String, state: TaskState?, limit: Int): List<Task> =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val condition = if (state != null) {
                    (TasksTable.queueName eq queueName) and (TasksTable.state eq state.name)
                } else {
                    TasksTable.queueName eq queueName
                }

                TasksTable.selectAll()
                    .where { condition }
                    .orderBy(
                        TasksTable.priority to SortOrder.DESC,
                        TasksTable.scheduleTimeMs to SortOrder.ASC,
                        TasksTable.createdAtMs to SortOrder.DESC
                    )
                    .limit(limit)
                    .map { it.toDomain() }
            }
        }

    /**
     * Adquire atomicamente (Claim + Lease) a próxima task elegível da fila (`state = SCHEDULED` e `scheduleTimeMs <= nowMs`),
     * ordenando primeiro por **`priority DESC`** (tasks críticas/altas furam a fila do backlog sob contenção) e depois por
     * `scheduleTimeMs ASC, createdAtMs ASC`.
     */
    override fun claimNextDueTask(
        queueName: String,
        nowMs: Long,
        leaseSafetyMarginMs: Long
    ): Task? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val row = TasksTable.selectAll()
                .where {
                    (TasksTable.queueName eq queueName) and
                        (TasksTable.state eq TaskState.SCHEDULED.name) and
                        (TasksTable.scheduleTimeMs lessEq nowMs)
                }
                .orderBy(
                    TasksTable.priority to SortOrder.DESC,
                    TasksTable.scheduleTimeMs to SortOrder.ASC,
                    TasksTable.createdAtMs to SortOrder.ASC
                )
                .limit(1)
                .singleOrNull()
                ?: return@transaction null

            val candidate = row.toDomain()
            val newAttemptCount = candidate.attemptCount + 1
            val newTotalExecCount = candidate.totalExecutionCount + 1
            val firstAttempt = candidate.firstAttemptAtMs ?: nowMs
            val leaseExpires = nowMs + candidate.dispatchDeadlineMs + leaseSafetyMarginMs

            val updated = TasksTable.update({
                (TasksTable.id eq candidate.id) and (TasksTable.state eq TaskState.SCHEDULED.name)
            }) {
                it[state] = TaskState.DISPATCHING.name
                it[attemptCount] = newAttemptCount
                it[totalExecutionCount] = newTotalExecCount
                it[firstAttemptAtMs] = firstAttempt
                it[lastAttemptAtMs] = nowMs
                it[leaseExpiresAtMs] = leaseExpires
            }

            if (updated == 0) return@transaction null

            candidate.copy(
                state = TaskState.DISPATCHING,
                attemptCount = newAttemptCount,
                totalExecutionCount = newTotalExecCount,
                firstAttemptAtMs = firstAttempt,
                lastAttemptAtMs = nowMs,
                leaseExpiresAtMs = leaseExpires
            )
        }
    }

    override fun findNextScheduledTimeForRunningQueues(): Long? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val minExpr = TasksTable.scheduleTimeMs.min()
            TasksTable.join(QueuesTable, JoinType.INNER, TasksTable.queueName, QueuesTable.name)
                .select(minExpr)
                .where {
                    (QueuesTable.state eq QueueState.RUNNING.name) and
                        (TasksTable.state eq TaskState.SCHEDULED.name)
                }
                .singleOrNull()
                ?.get(minExpr)
        }
    }

    override fun findNextScheduledTimeForQueue(queueName: String): Long? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val minExpr = TasksTable.scheduleTimeMs.min()
            TasksTable.select(minExpr)
                .where {
                    (TasksTable.queueName eq queueName) and
                        (TasksTable.state eq TaskState.SCHEDULED.name)
                }
                .singleOrNull()
                ?.get(minExpr)
        }
    }

    override fun markSucceeded(
        taskId: String,
        statusCode: Int,
        completedAtMs: Long,
        attempt: TaskAttempt
    ): Task? = synchronized(SqliteWriteLock) {
        transaction(database) {
            insertAttempt(attempt)

            TasksTable.update({ TasksTable.id eq taskId }) {
                it[state] = TaskState.SUCCEEDED.name
                it[lastStatusCode] = statusCode
                it[lastErrorMessage] = null
                it[leaseExpiresAtMs] = null
                it[TasksTable.completedAtMs] = completedAtMs
            }

            TasksTable.selectAll()
                .where { TasksTable.id eq taskId }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun markRetryScheduled(
        taskId: String,
        nextScheduleTimeMs: Long,
        lastStatusCode: Int?,
        lastErrorMessage: String?,
        attempt: TaskAttempt
    ): Task? = synchronized(SqliteWriteLock) {
        transaction(database) {
            insertAttempt(attempt)

            TasksTable.update({ TasksTable.id eq taskId }) {
                it[state] = TaskState.SCHEDULED.name
                it[scheduleTimeMs] = nextScheduleTimeMs
                it[TasksTable.lastStatusCode] = lastStatusCode
                it[TasksTable.lastErrorMessage] = lastErrorMessage
                it[leaseExpiresAtMs] = null
            }

            TasksTable.selectAll()
                .where { TasksTable.id eq taskId }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun markDeadLetter(
        taskId: String,
        lastStatusCode: Int?,
        lastErrorMessage: String,
        completedAtMs: Long,
        attempt: TaskAttempt
    ): Task? = synchronized(SqliteWriteLock) {
        transaction(database) {
            insertAttempt(attempt)

            TasksTable.update({ TasksTable.id eq taskId }) {
                it[state] = TaskState.DEAD_LETTER.name
                it[TasksTable.lastStatusCode] = lastStatusCode
                it[TasksTable.lastErrorMessage] = lastErrorMessage
                it[leaseExpiresAtMs] = null
                it[TasksTable.completedAtMs] = completedAtMs
            }

            TasksTable.selectAll()
                .where { TasksTable.id eq taskId }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun findExpiredLeases(nowMs: Long): List<Task> = synchronized(SqliteWriteLock) {
        transaction(database) {
            TasksTable.selectAll()
                .where {
                    (TasksTable.state eq TaskState.DISPATCHING.name) and
                        (TasksTable.leaseExpiresAtMs lessEq nowMs)
                }
                .map { it.toDomain() }
        }
    }

    override fun forceScheduleNow(queueName: String, taskName: String, nowMs: Long): Task? =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val id = Task.buildId(queueName, taskName)
                val current = TasksTable.selectAll()
                    .where { TasksTable.id eq id }
                    .singleOrNull()
                    ?.toDomain()
                    ?: return@transaction null

                if (current.state != TaskState.SCHEDULED) {
                    throw InvalidTaskStateException(taskName, current.state, "run")
                }

                TasksTable.update({ TasksTable.id eq id }) {
                    it[scheduleTimeMs] = nowMs
                }

                current.copy(scheduleTimeMs = nowMs)
            }
        }

    override fun replayTask(queueName: String, taskName: String, nowMs: Long): Task? =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val id = Task.buildId(queueName, taskName)
                val current = TasksTable.selectAll()
                    .where { TasksTable.id eq id }
                    .singleOrNull()
                    ?.toDomain()
                    ?: return@transaction null

                if (current.state != TaskState.DEAD_LETTER && current.state != TaskState.CANCELED) {
                    throw InvalidTaskStateException(taskName, current.state, "replay")
                }

                TasksTable.update({ TasksTable.id eq id }) {
                    it[state] = TaskState.SCHEDULED.name
                    it[scheduleTimeMs] = nowMs
                    it[attemptCount] = 0
                    it[firstAttemptAtMs] = null
                    it[leaseExpiresAtMs] = null
                    it[completedAtMs] = null
                }

                current.copy(
                    state = TaskState.SCHEDULED,
                    scheduleTimeMs = nowMs,
                    attemptCount = 0,
                    firstAttemptAtMs = null,
                    leaseExpiresAtMs = null,
                    completedAtMs = null
                )
            }
        }

    override fun replayAllDeadLetter(queueName: String, nowMs: Long): Int =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TasksTable.update({
                    (TasksTable.queueName eq queueName) and (TasksTable.state eq TaskState.DEAD_LETTER.name)
                }) {
                    it[state] = TaskState.SCHEDULED.name
                    it[scheduleTimeMs] = nowMs
                    it[attemptCount] = 0
                    it[firstAttemptAtMs] = null
                    it[leaseExpiresAtMs] = null
                    it[completedAtMs] = null
                }
            }
        }

    override fun cancelTask(queueName: String, taskName: String, nowMs: Long): Task? =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val id = Task.buildId(queueName, taskName)
                val current = TasksTable.selectAll()
                    .where { TasksTable.id eq id }
                    .singleOrNull()
                    ?.toDomain()
                    ?: return@transaction null

                if (current.state == TaskState.SUCCEEDED || current.state == TaskState.CANCELED) {
                    throw InvalidTaskStateException(taskName, current.state, "cancel")
                }

                TasksTable.update({ TasksTable.id eq id }) {
                    it[state] = TaskState.CANCELED.name
                    it[leaseExpiresAtMs] = null
                    it[completedAtMs] = nowMs
                }

                current.copy(
                    state = TaskState.CANCELED,
                    leaseExpiresAtMs = null,
                    completedAtMs = nowMs
                )
            }
        }

    override fun purgeQueue(queueName: String, nowMs: Long): Int =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TasksTable.update({
                    (TasksTable.queueName eq queueName) and (TasksTable.state eq TaskState.SCHEDULED.name)
                }) {
                    it[state] = TaskState.CANCELED.name
                    it[completedAtMs] = nowMs
                }
            }
        }

    override fun findAttemptsByTask(taskId: String): List<TaskAttempt> =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TaskAttemptsTable.selectAll()
                    .where { TaskAttemptsTable.taskId eq taskId }
                    .orderBy(TaskAttemptsTable.id to SortOrder.ASC)
                    .map { it.toAttemptDomain() }
            }
        }

    override fun findRecentAttempts(limit: Int): List<TaskAttempt> =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TaskAttemptsTable.selectAll()
                    .orderBy(TaskAttemptsTable.id to SortOrder.DESC)
                    .limit(limit)
                    .map { it.toAttemptDomain() }
            }
        }

    override fun getQueueStats(queueName: String): QueueStats =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                val countExpr = TasksTable.id.count()
                val countsByState = TasksTable
                    .select(TasksTable.state, countExpr)
                    .where { TasksTable.queueName eq queueName }
                    .groupBy(TasksTable.state)
                    .associate { it[TasksTable.state] to it[countExpr] }

                val minScheduleExpr = TasksTable.scheduleTimeMs.min()
                val nextScheduled = TasksTable
                    .select(minScheduleExpr)
                    .where {
                        (TasksTable.queueName eq queueName) and
                            (TasksTable.state eq TaskState.SCHEDULED.name)
                    }
                    .singleOrNull()
                    ?.get(minScheduleExpr)

                QueueStats(
                    queueName = queueName,
                    scheduledCount = countsByState[TaskState.SCHEDULED.name] ?: 0L,
                    dispatchingCount = countsByState[TaskState.DISPATCHING.name] ?: 0L,
                    succeededCount = countsByState[TaskState.SUCCEEDED.name] ?: 0L,
                    deadLetterCount = countsByState[TaskState.DEAD_LETTER.name] ?: 0L,
                    canceledCount = countsByState[TaskState.CANCELED.name] ?: 0L,
                    nextScheduledAtMs = nextScheduled
                )
            }
        }

    override fun cleanupExpiredTombstones(nowMs: Long): Int =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TaskTombstonesTable.deleteWhere { TaskTombstonesTable.expiresAtMs lessEq nowMs }
            }
        }

    override fun pruneCompletedTasks(completedBeforeMs: Long?, dlqBeforeMs: Long?): Int =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                var removed = 0
                if (completedBeforeMs != null) {
                    removed += TasksTable.deleteWhere {
                        (TasksTable.state inList listOf(TaskState.SUCCEEDED.name, TaskState.CANCELED.name)) and
                            (TasksTable.completedAtMs lessEq completedBeforeMs)
                    }
                }
                if (dlqBeforeMs != null) {
                    removed += TasksTable.deleteWhere {
                        (TasksTable.state eq TaskState.DEAD_LETTER.name) and
                            (TasksTable.completedAtMs lessEq dlqBeforeMs)
                    }
                }
                removed
            }
        }

    override fun findActiveTombstones(queueName: String, nowMs: Long): List<TombstoneInfo> =
        synchronized(SqliteWriteLock) {
            transaction(database) {
                TaskTombstonesTable.selectAll()
                    .where { TaskTombstonesTable.queueName eq queueName }
                    .orderBy(TaskTombstonesTable.createdAtMs to SortOrder.DESC)
                    .limit(50)
                    .map {
                        TombstoneInfo(
                            queueName = it[TaskTombstonesTable.queueName],
                            taskName = it[TaskTombstonesTable.taskName],
                            createdAtMs = it[TaskTombstonesTable.createdAtMs],
                            expiresAtMs = it[TaskTombstonesTable.expiresAtMs]
                        )
                    }
                    .filter { it.expiresAtMs > nowMs }
            }
        }

    private fun insertAttempt(attempt: TaskAttempt) {
        TaskAttemptsTable.insert {
            it[taskId] = attempt.taskId
            it[queueName] = attempt.queueName
            it[taskName] = attempt.taskName
            it[attemptNumber] = attempt.attemptNumber
            it[startedAtMs] = attempt.startedAtMs
            it[finishedAtMs] = attempt.finishedAtMs
            it[durationMs] = attempt.durationMs
            it[statusCode] = attempt.statusCode
            it[responseSnippet] = attempt.responseSnippet
            it[errorType] = attempt.errorType
            it[errorMessage] = attempt.errorMessage
            it[outcome] = attempt.outcome.name
            it[nextScheduleTimeMs] = attempt.nextScheduleTimeMs
            it[traceparent] = attempt.traceparent
        }
    }

    private fun ResultRow.toDomain(): Task {
        val headersMap: Map<String, String> = try {
            json.decodeFromString(this[TasksTable.headersJson])
        } catch (_: Exception) {
            emptyMap()
        }
        return Task(
            id = this[TasksTable.id],
            queueName = this[TasksTable.queueName],
            taskName = this[TasksTable.taskName],
            state = TaskState.valueOf(this[TasksTable.state]),
            httpRequest = HttpRequestSpec(
                method = HttpMethodType.valueOf(this[TasksTable.httpMethod]),
                url = this[TasksTable.targetUrl],
                headers = headersMap,
                body = this[TasksTable.body]
            ),
            priority = this[TasksTable.priority],
            scheduleTimeMs = this[TasksTable.scheduleTimeMs],
            dispatchDeadlineMs = this[TasksTable.dispatchDeadlineMs],
            traceparent = this[TasksTable.traceparent],
            attemptCount = this[TasksTable.attemptCount],
            totalExecutionCount = this[TasksTable.totalExecutionCount],
            firstAttemptAtMs = this[TasksTable.firstAttemptAtMs],
            lastAttemptAtMs = this[TasksTable.lastAttemptAtMs],
            leaseExpiresAtMs = this[TasksTable.leaseExpiresAtMs],
            lastErrorMessage = this[TasksTable.lastErrorMessage],
            lastStatusCode = this[TasksTable.lastStatusCode],
            createdAtMs = this[TasksTable.createdAtMs],
            completedAtMs = this[TasksTable.completedAtMs]
        )
    }

    private fun ResultRow.toAttemptDomain(): TaskAttempt = TaskAttempt(
        id = this[TaskAttemptsTable.id],
        taskId = this[TaskAttemptsTable.taskId],
        queueName = this[TaskAttemptsTable.queueName],
        taskName = this[TaskAttemptsTable.taskName],
        attemptNumber = this[TaskAttemptsTable.attemptNumber],
        startedAtMs = this[TaskAttemptsTable.startedAtMs],
        finishedAtMs = this[TaskAttemptsTable.finishedAtMs],
        durationMs = this[TaskAttemptsTable.durationMs],
        statusCode = this[TaskAttemptsTable.statusCode],
        responseSnippet = this[TaskAttemptsTable.responseSnippet],
        errorType = this[TaskAttemptsTable.errorType],
        errorMessage = this[TaskAttemptsTable.errorMessage],
        outcome = AttemptOutcome.valueOf(this[TaskAttemptsTable.outcome]),
        nextScheduleTimeMs = this[TaskAttemptsTable.nextScheduleTimeMs],
        traceparent = this[TaskAttemptsTable.traceparent]
    )
}
