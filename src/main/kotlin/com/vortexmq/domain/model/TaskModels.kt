package com.vortexmq.domain.model

import com.vortexmq.domain.policy.TraceContext
import kotlinx.serialization.Serializable

/**
 * Ciclo de vida completo de uma Task no VortexMQ.
 *
 * - [SCHEDULED]: Aguardando `scheduleTimeMs <= now` e disponibilidade de RateLimit/Concorrência/CircuitBreaker.
 * - [DISPATCHING]: Adquirida pelo Dispatcher com um Lease ativo (`leaseExpiresAtMs`), chamada HTTP em andamento.
 * - [SUCCEEDED]: Worker retornou status HTTP `200..299`.
 * - [DEAD_LETTER]: Esgotou `maxAttempts` ou `maxRetryDurationMs` sem sucesso. Pode sofrer Replay.
 * - [CANCELED]: Cancelada manualmente via API ou via operação de Purge na fila.
 */
@Serializable
enum class TaskState {
    SCHEDULED,
    DISPATCHING,
    SUCCEEDED,
    DEAD_LETTER,
    CANCELED
}

@Serializable
enum class HttpMethodType {
    POST,
    PUT,
    PATCH,
    DELETE,
    GET
}

/**
 * Especificação da chamada HTTP Push que será disparada ao worker de destino.
 */
@Serializable
data class HttpRequestSpec(
    val method: HttpMethodType = HttpMethodType.POST,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null
)

/**
 * Entidade de Tarefa (Task) agendada em uma fila.
 * Inclui `traceparent` (W3C Trace Context) para correlação de Distributed Tracing assíncrono ponta a ponta.
 */
@Serializable
data class Task(
    val id: String,
    val queueName: String,
    val taskName: String,
    val state: TaskState,
    val httpRequest: HttpRequestSpec,
    val scheduleTimeMs: Long,
    val dispatchDeadlineMs: Long = 30_000L,
    val traceparent: String = TraceContext.normalizeOrCreate(null),
    val attemptCount: Int = 0,
    val totalExecutionCount: Int = 0,
    val firstAttemptAtMs: Long? = null,
    val lastAttemptAtMs: Long? = null,
    val leaseExpiresAtMs: Long? = null,
    val lastErrorMessage: String? = null,
    val lastStatusCode: Int? = null,
    val createdAtMs: Long,
    val completedAtMs: Long? = null
) {
    companion object {
        fun buildId(queueName: String, taskName: String): String = "$queueName:$taskName"
    }
}

/**
 * Resultado de uma tentativa individual de disparo HTTP.
 */
@Serializable
enum class AttemptOutcome {
    SUCCESS,
    RETRY_SCHEDULED,
    MOVED_TO_DLQ,
    LEASE_EXPIRED
}

/**
 * Registro imutável de auditoria para cada tentativa de execução de uma Task.
 */
@Serializable
data class TaskAttempt(
    val id: Long = 0,
    val taskId: String,
    val queueName: String,
    val taskName: String,
    val attemptNumber: Int,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val durationMs: Long,
    val statusCode: Int? = null,
    val responseSnippet: String? = null,
    val errorType: String? = null,
    val errorMessage: String? = null,
    val outcome: AttemptOutcome,
    val nextScheduleTimeMs: Long? = null,
    val traceparent: String? = null
)
