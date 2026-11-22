package com.vortexmq.infrastructure.persistence

import com.vortexmq.domain.model.DeadLetterConfig
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueAlreadyExistsException
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.RateLimits
import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.port.QueueRepository
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/**
 * Lock compartilhado para coordenar transações de escrita no SQLite entre múltiplas coroutines
 * sem depender apenas do busy_timeout do driver JDBC.
 */
object SqliteWriteLock

class SqliteQueueRepository(
    private val database: Database
) : QueueRepository {

    override fun create(queue: Queue): Queue = synchronized(SqliteWriteLock) {
        transaction(database) {
            val existing = QueuesTable.selectAll()
                .where { QueuesTable.name eq queue.name }
                .singleOrNull()

            if (existing != null) {
                throw QueueAlreadyExistsException(queue.name)
            }

            QueuesTable.insert {
                it[name] = queue.name
                it[state] = queue.state.name
                it[maxDispatchesPerSecond] = queue.rateLimits.maxDispatchesPerSecond
                it[maxBurstSize] = queue.rateLimits.maxBurstSize
                it[maxConcurrentDispatches] = queue.rateLimits.maxConcurrentDispatches
                it[maxAttempts] = queue.retryConfig.maxAttempts
                it[maxRetryDurationMs] = queue.retryConfig.maxRetryDurationMs
                it[minBackoffMs] = queue.retryConfig.minBackoffMs
                it[maxBackoffMs] = queue.retryConfig.maxBackoffMs
                it[maxDoublings] = queue.retryConfig.maxDoublings
                it[tombstoneTtlMs] = queue.tombstoneTtlMs
                it[deadLetterWebhookUrl] = queue.deadLetterConfig.webhookUrl
                it[createdAtMs] = queue.createdAtMs
                it[updatedAtMs] = queue.updatedAtMs
            }

            queue
        }
    }

    override fun findByName(name: String): Queue? = synchronized(SqliteWriteLock) {
        transaction(database) {
            QueuesTable.selectAll()
                .where { QueuesTable.name eq name }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun findAll(): List<Queue> = synchronized(SqliteWriteLock) {
        transaction(database) {
            QueuesTable.selectAll()
                .orderBy(QueuesTable.createdAtMs to SortOrder.ASC)
                .map { it.toDomain() }
        }
    }

    override fun updateConfig(
        name: String,
        rateLimits: RateLimits?,
        retryConfig: RetryConfig?,
        deadLetterConfig: DeadLetterConfig?,
        tombstoneTtlMs: Long?,
        nowMs: Long
    ): Queue? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val current = QueuesTable.selectAll()
                .where { QueuesTable.name eq name }
                .singleOrNull()
                ?.toDomain()
                ?: return@transaction null

            val newRate = rateLimits ?: current.rateLimits
            val newRetry = retryConfig ?: current.retryConfig
            val newDlq = deadLetterConfig ?: current.deadLetterConfig
            val newTtl = tombstoneTtlMs ?: current.tombstoneTtlMs

            QueuesTable.update({ QueuesTable.name eq name }) {
                it[maxDispatchesPerSecond] = newRate.maxDispatchesPerSecond
                it[maxBurstSize] = newRate.maxBurstSize
                it[maxConcurrentDispatches] = newRate.maxConcurrentDispatches
                it[maxAttempts] = newRetry.maxAttempts
                it[maxRetryDurationMs] = newRetry.maxRetryDurationMs
                it[minBackoffMs] = newRetry.minBackoffMs
                it[maxBackoffMs] = newRetry.maxBackoffMs
                it[maxDoublings] = newRetry.maxDoublings
                it[QueuesTable.tombstoneTtlMs] = newTtl
                it[deadLetterWebhookUrl] = newDlq.webhookUrl
                it[updatedAtMs] = nowMs
            }

            current.copy(
                rateLimits = newRate,
                retryConfig = newRetry,
                deadLetterConfig = newDlq,
                tombstoneTtlMs = newTtl,
                updatedAtMs = nowMs
            )
        }
    }

    override fun updateState(name: String, state: QueueState, nowMs: Long): Queue? = synchronized(SqliteWriteLock) {
        transaction(database) {
            val updatedRows = QueuesTable.update({ QueuesTable.name eq name }) {
                it[QueuesTable.state] = state.name
                it[updatedAtMs] = nowMs
            }
            if (updatedRows == 0) return@transaction null
            QueuesTable.selectAll()
                .where { QueuesTable.name eq name }
                .singleOrNull()
                ?.toDomain()
        }
    }

    override fun delete(name: String): Boolean = synchronized(SqliteWriteLock) {
        transaction(database) {
            QueuesTable.deleteWhere { QueuesTable.name eq name } > 0
        }
    }

    private fun ResultRow.toDomain(): Queue = Queue(
        name = this[QueuesTable.name],
        state = QueueState.valueOf(this[QueuesTable.state]),
        rateLimits = RateLimits(
            maxDispatchesPerSecond = this[QueuesTable.maxDispatchesPerSecond],
            maxBurstSize = this[QueuesTable.maxBurstSize],
            maxConcurrentDispatches = this[QueuesTable.maxConcurrentDispatches]
        ),
        retryConfig = RetryConfig(
            maxAttempts = this[QueuesTable.maxAttempts],
            maxRetryDurationMs = this[QueuesTable.maxRetryDurationMs],
            minBackoffMs = this[QueuesTable.minBackoffMs],
            maxBackoffMs = this[QueuesTable.maxBackoffMs],
            maxDoublings = this[QueuesTable.maxDoublings]
        ),
        deadLetterConfig = DeadLetterConfig(
            webhookUrl = this[QueuesTable.deadLetterWebhookUrl]
        ),
        tombstoneTtlMs = this[QueuesTable.tombstoneTtlMs],
        createdAtMs = this[QueuesTable.createdAtMs],
        updatedAtMs = this[QueuesTable.updatedAtMs]
    )
}
