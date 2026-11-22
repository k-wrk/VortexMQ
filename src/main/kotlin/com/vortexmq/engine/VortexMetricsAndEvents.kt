package com.vortexmq.engine

import com.vortexmq.domain.model.AttemptOutcome
import com.vortexmq.domain.model.CircuitBreakerState
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueStats
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Evento em tempo real emitido pelo VortexMQ via **Server-Sent Events (SSE)** (`GET /api/v1/events/stream`).
 */
@Serializable
data class VortexRealtimeEvent(
    val id: Long,
    val type: String, // "TASK_INGESTED", "TASK_SUCCEEDED", "TASK_RETRY", "TASK_DLQ", "CIRCUIT_STATE_CHANGED", "TOMBSTONE_REJECTED"
    val queueName: String,
    val taskName: String? = null,
    val traceId: String? = null,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Hub Pub/Sub em memória baseado em `SharedFlow` para streaming de Server-Sent Events (SSE).
 */
object VortexEventHub {
    private val seq = AtomicLong(1)
    private val _events = MutableSharedFlow<VortexRealtimeEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<VortexRealtimeEvent> = _events.asSharedFlow()

    fun publish(
        type: String,
        queueName: String,
        taskName: String? = null,
        traceId: String? = null,
        message: String
    ) {
        _events.tryEmit(
            VortexRealtimeEvent(
                id = seq.getAndIncrement(),
                type = type,
                queueName = queueName,
                taskName = taskName,
                traceId = traceId,
                message = message,
                timestampMs = System.currentTimeMillis()
            )
        )
    }
}

@Serializable
data class MetricsSnapshotResponse(
    val tasksIngestedTotal: Long,
    val tasksTombstoneRejectedTotal: Long,
    val dispatchesByOutcome: Map<String, Long>,
    val dispatchDurationCount: Long,
    val dispatchDurationSumMs: Long,
    val averageDispatchLatencyMs: Double,
    val circuitBreakerTripsTotal: Long
)

/**
 * Registro central de métricas operacionais do VortexMQ.
 * Expõe tanto formato texto **Prometheus** (`GET /metrics`) quanto JSON (`GET /api/v1/metrics`).
 */
object VortexMetricsRegistry {
    private val tasksIngested = AtomicLong(0)
    private val tombstoneRejections = AtomicLong(0)
    private val dispatchesByOutcome = ConcurrentHashMap<String, AtomicLong>()
    private val dispatchDurationSumMs = AtomicLong(0)
    private val dispatchDurationCount = AtomicLong(0)
    private val circuitBreakerTrips = AtomicLong(0)

    init {
        AttemptOutcome.entries.forEach {
            dispatchesByOutcome[it.name] = AtomicLong(0)
        }
    }

    fun recordTaskIngested() {
        tasksIngested.incrementAndGet()
    }

    fun recordTombstoneRejected() {
        tombstoneRejections.incrementAndGet()
    }

    fun recordDispatchOutcome(outcome: AttemptOutcome, durationMs: Long) {
        dispatchesByOutcome.computeIfAbsent(outcome.name) { AtomicLong(0) }.incrementAndGet()
        dispatchDurationSumMs.addAndGet(durationMs.coerceAtLeast(0L))
        dispatchDurationCount.incrementAndGet()
    }

    fun recordCircuitBreakerTrip() {
        circuitBreakerTrips.incrementAndGet()
    }

    fun snapshot(): MetricsSnapshotResponse {
        val count = dispatchDurationCount.get()
        val sum = dispatchDurationSumMs.get()
        val avg = if (count > 0) (Math.round((sum.toDouble() / count) * 100.0) / 100.0) else 0.0
        return MetricsSnapshotResponse(
            tasksIngestedTotal = tasksIngested.get(),
            tasksTombstoneRejectedTotal = tombstoneRejections.get(),
            dispatchesByOutcome = dispatchesByOutcome.mapValues { it.value.get() },
            dispatchDurationCount = count,
            dispatchDurationSumMs = sum,
            averageDispatchLatencyMs = avg,
            circuitBreakerTripsTotal = circuitBreakerTrips.get()
        )
    }

    /**
     * Formata todas as métricas globais e por fila no padrão oficial Prometheus Text Exposition Format (`0.0.4`).
     */
    fun toPrometheusText(queuesWithStats: List<Pair<Queue, QueueStats>>): String = buildString {
        appendLine("# HELP vortexmq_tasks_ingested_total Total de tasks aceitas na ingestao.")
        appendLine("# TYPE vortexmq_tasks_ingested_total counter")
        appendLine("vortexmq_tasks_ingested_total ${tasksIngested.get()}")

        appendLine("# HELP vortexmq_tasks_tombstone_rejected_total Total de tasks rejeitadas por colisao de Tombstone (HTTP 409).")
        appendLine("# TYPE vortexmq_tasks_tombstone_rejected_total counter")
        appendLine("vortexmq_tasks_tombstone_rejected_total ${tombstoneRejections.get()}")

        appendLine("# HELP vortexmq_circuit_breaker_trips_total Total de aberturas de Circuit Breaker (CLOSED/HALF_OPEN -> OPEN).")
        appendLine("# TYPE vortexmq_circuit_breaker_trips_total counter")
        appendLine("vortexmq_circuit_breaker_trips_total ${circuitBreakerTrips.get()}")

        appendLine("# HELP vortexmq_dispatches_total Total de tentativas de disparo HTTP por desfecho.")
        appendLine("# TYPE vortexmq_dispatches_total counter")
        for ((outcome, counter) in dispatchesByOutcome) {
            appendLine("vortexmq_dispatches_total{outcome=\"$outcome\"} ${counter.get()}")
        }

        appendLine("# HELP vortexmq_dispatch_duration_ms_sum Soma das latencias de disparo HTTP em ms.")
        appendLine("# TYPE vortexmq_dispatch_duration_ms_sum counter")
        appendLine("vortexmq_dispatch_duration_ms_sum ${dispatchDurationSumMs.get()}")

        appendLine("# HELP vortexmq_dispatch_duration_ms_count Total de disparos HTTP medidos.")
        appendLine("# TYPE vortexmq_dispatch_duration_ms_count counter")
        appendLine("vortexmq_dispatch_duration_ms_count ${dispatchDurationCount.get()}")

        appendLine("# HELP vortexmq_queue_tasks Quantidade de tasks por fila e estado.")
        appendLine("# TYPE vortexmq_queue_tasks gauge")
        appendLine("# HELP vortexmq_queue_inflight Requisicoes HTTP simultaneas em voo (Semaforo L).")
        appendLine("# TYPE vortexmq_queue_inflight gauge")
        appendLine("# HELP vortexmq_queue_available_tokens Tokens disponiveis no Token Bucket da fila.")
        appendLine("# TYPE vortexmq_queue_available_tokens gauge")
        appendLine("# HELP vortexmq_queue_circuit_state Estado do Circuit Breaker (0=CLOSED, 1=HALF_OPEN, 2=OPEN).")
        appendLine("# TYPE vortexmq_queue_circuit_state gauge")

        for ((queue, stats) in queuesWithStats) {
            val q = queue.name
            appendLine("vortexmq_queue_tasks{queue=\"$q\",state=\"SCHEDULED\"} ${stats.scheduledCount}")
            appendLine("vortexmq_queue_tasks{queue=\"$q\",state=\"DISPATCHING\"} ${stats.dispatchingCount}")
            appendLine("vortexmq_queue_tasks{queue=\"$q\",state=\"SUCCEEDED\"} ${stats.succeededCount}")
            appendLine("vortexmq_queue_tasks{queue=\"$q\",state=\"DEAD_LETTER\"} ${stats.deadLetterCount}")
            appendLine("vortexmq_queue_tasks{queue=\"$q\",state=\"CANCELED\"} ${stats.canceledCount}")
            appendLine("vortexmq_queue_inflight{queue=\"$q\"} ${stats.inFlightCount}")
            appendLine("vortexmq_queue_available_tokens{queue=\"$q\"} ${stats.availableTokens}")
            val cbCode = when (stats.circuitBreaker.state) {
                CircuitBreakerState.CLOSED -> 0
                CircuitBreakerState.HALF_OPEN -> 1
                CircuitBreakerState.OPEN -> 2
            }
            appendLine("vortexmq_queue_circuit_state{queue=\"$q\"} $cbCode")
        }
    }
}
