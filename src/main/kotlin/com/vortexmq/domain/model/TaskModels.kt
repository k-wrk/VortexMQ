package com.vortexmq.domain.model

import com.vortexmq.domain.policy.TraceContext
import kotlinx.serialization.Serializable

/**
 * Ciclo de vida completo de uma Task no VortexMQ.
 *
 * - [SCHEDULED]: Aguardando `scheduleTimeMs <= now` e disponibilidade de RateLimit/Concorrência/CircuitBreaker.
 * - [DISPATCHING]: Adquirida pelo Dispatcher com um Lease ativo (`leaseExpiresAtMs`), chamada HTTP em andamento.
 * - [SUCCEEDED]: Worker retornou status HTTP `200..299`.
 * - [DEAD_LETTER]: Esgotou `maxAttempts`, `maxRetryDurationMs` ou bateu em `nonRetryableStatusCodes`. Pode sofrer Replay.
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
 *
 * @property priority Peso de prioridade para escalonamento sob contenção (`-10` = LOW, `0` = NORMAL, `10` = HIGH, `20` = CRITICAL).
 *   Quando múltiplas tasks já atingiram `scheduleTimeMs <= now` e aguardam tokens do Rate Limiter ou vagas do Semáforo,
 *   o Dispatcher seleciona primeiro as tasks de maior `priority`.
 * @property traceparent Identificador W3C Trace Context (`00-traceId-spanId-01`) para Distributed Tracing assíncrono.
 */
@Serializable
data class Task(
    val id: String,
    val queueName: String,
    val taskName: String,
    val state: TaskState,
    val httpRequest: HttpRequestSpec,
    val priority: Int = 0,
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
        const val PRIORITY_LOW = -10
        const val PRIORITY_NORMAL = 0
        const val PRIORITY_HIGH = 10
        const val PRIORITY_CRITICAL = 20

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
