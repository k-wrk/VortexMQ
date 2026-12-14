package com.vortexmq.port

import com.vortexmq.domain.model.QueueStats
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.model.TaskState

/**
 * Porta de Saída (Outbound Port) para persistência transacional de Tasks, Tentativas (Attempts) e Tombstones.
 */
interface TaskRepository {
    /**
     * Cria uma nova task verificando atomicamente se existe uma Tombstone ativa para `(queueName, taskName)`.
     * Caso exista uma Tombstone cujo `expiresAtMs > nowMs`, lança `TaskAlreadyExistsException` (HTTP 409).
     */
    fun createWithTombstone(task: Task, tombstoneTtlMs: Long, nowMs: Long): Task

    fun findByQueueAndName(queueName: String, taskName: String): Task?

    fun findByQueue(
        queueName: String,
        state: TaskState? = null,
        limit: Int = 100
    ): List<Task>

    /**
     * Adquire atomicamente (Claim + Lease) a próxima task elegível da fila (`state = SCHEDULED` e `scheduleTimeMs <= nowMs`),
     * transitando-a para `DISPATCHING`, incrementando `attemptCount` e `totalExecutionCount`, e definindo
     * `leaseExpiresAtMs = nowMs + task.dispatchDeadlineMs + leaseSafetyMarginMs`.
     */
    fun claimNextDueTask(
        queueName: String,
        nowMs: Long,
        leaseSafetyMarginMs: Long = 5_000L
    ): Task?

    /**
     * Retorna o menor `scheduleTimeMs` dentre todas as tasks `SCHEDULED` em filas `RUNNING`,
     * permitindo ao Scheduler dormir exatamente até o próximo disparo sem fazer polling inútil.
     */
    fun findNextScheduledTimeForRunningQueues(): Long?

    /**
     * Retorna o menor `scheduleTimeMs` para uma fila específica.
     */
    fun findNextScheduledTimeForQueue(queueName: String): Long?

    /**
     * Finaliza uma tentativa com sucesso (`DISPATCHING` -> `SUCCEEDED`) e grava o registro em `task_attempts`.
     */
    fun markSucceeded(
        taskId: String,
        statusCode: Int,
        completedAtMs: Long,
        attempt: TaskAttempt
    ): Task?

    /**
     * Reagenda uma task após falha (`DISPATCHING` -> `SCHEDULED`) com o novo `nextScheduleTimeMs` calculado pelo Backoff
     * e grava o registro em `task_attempts`.
     */
    fun markRetryScheduled(
        taskId: String,
        nextScheduleTimeMs: Long,
        lastStatusCode: Int?,
        lastErrorMessage: String?,
        attempt: TaskAttempt
    ): Task?

    /**
     * Move a task para a Dead Letter Queue (`DISPATCHING` -> `DEAD_LETTER`) quando esgota tentativas ou tempo máximo,
     * gravando o registro em `task_attempts`.
     */
    fun markDeadLetter(
        taskId: String,
        lastStatusCode: Int?,
        lastErrorMessage: String,
        completedAtMs: Long,
        attempt: TaskAttempt
    ): Task?

    /**
     * Encontra tasks presas em `DISPATCHING` cujo lease expirou (`leaseExpiresAtMs < nowMs`),
     * permitindo ao Lease Reaper recuperá-las.
     */
    fun findExpiredLeases(nowMs: Long): List<Task>

    /**
     * Força uma task `SCHEDULED` para executar imediatamente (`scheduleTimeMs = nowMs`).
     */
    fun forceScheduleNow(queueName: String, taskName: String, nowMs: Long): Task?

    /**
     * Faz o Replay (Redrive) de uma task da DLQ (`DEAD_LETTER` ou `CANCELED` -> `SCHEDULED`),
     * zerando `attemptCount` e `firstAttemptAtMs` para um novo ciclo completo de retentativas,
     * mas preservando `totalExecutionCount` e todo o histórico de `task_attempts`.
     */
    fun replayTask(queueName: String, taskName: String, nowMs: Long): Task?

    /**
     * Faz o Replay em lote de todas as tasks em `DEAD_LETTER` de uma fila.
     * @return Quantidade de tasks reenfileiradas.
     */
    fun replayAllDeadLetter(queueName: String, nowMs: Long): Int

    /**
     * Cancela uma task individual (`SCHEDULED` -> `CANCELED`). Mantém a tombstone ativa.
     */
    fun cancelTask(queueName: String, taskName: String, nowMs: Long): Task?

    /**
     * Cancela todas as tasks `SCHEDULED` de uma fila (operação de Purge).
     */
    fun purgeQueue(queueName: String, nowMs: Long): Int

    /**
     * Lista o histórico de tentativas (`TaskAttempt`) de uma task específica, ordenado por `attemptNumber`.
     */
    fun findAttemptsByTask(taskId: String): List<TaskAttempt>

    /**
     * Lista as tentativas mais recentes de todas as filas (para telemetria em tempo real no Dashboard).
     */
    fun findRecentAttempts(limit: Int = 30): List<TaskAttempt>

    /**
     * Calcula contadores por estado para uma fila.
     */
    fun getQueueStats(queueName: String): QueueStats

    /**
     * Removes expired tombstones (`expiresAtMs <= nowMs`).
     */
    fun cleanupExpiredTombstones(nowMs: Long): Int

    /**
     * Prunes terminal tasks (`SUCCEEDED`, `CANCELED`, and optionally `DEAD_LETTER`)
     * older than the configured retention cutoffs, cascading to `task_attempts`.
     */
    fun pruneCompletedTasks(completedBeforeMs: Long?, dlqBeforeMs: Long?): Int = 0

    /**
     * Lists active tombstones for a queue.
     */
    fun findActiveTombstones(queueName: String, nowMs: Long): List<TombstoneInfo>
}

@kotlinx.serialization.Serializable
data class TombstoneInfo(
    val queueName: String,
    val taskName: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
)
