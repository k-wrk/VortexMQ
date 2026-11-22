package com.vortexmq.engine

import com.vortexmq.domain.model.AttemptOutcome
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.QueueStats
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.policy.RetryDecision
import com.vortexmq.domain.policy.RetryPolicyEvaluator
import com.vortexmq.domain.policy.TraceContext
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.TaskRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Estado em memória de cada fila gerenciado pelo motor de execução:
 * - [tokenBucket]: Rate Limiter contínuo (`maxDispatchesPerSecond` e `maxBurstSize`).
 * - [circuitBreaker]: Máquina de estados (`CLOSED` -> `OPEN` -> `HALF_OPEN`) para proteção contra quedas do destino.
 * - [inFlightCount]: Semáforo reativo não-bloqueante que rastreia quantas requisições HTTP estão em voo
 *   (`maxConcurrentDispatches`).
 */
class QueueRuntimeContext(
    queue: Queue,
    nowMs: Long
) {
    val tokenBucket = TokenBucket(queue.rateLimits, nowMs)
    val circuitBreaker = QueueCircuitBreaker(queue.circuitBreakerConfig)
    val inFlightCount = AtomicInteger(0)
}

/**
 * Motor Central de Agendamento e Disparo (Task Scheduler & Dispatcher Engine).
 */
class TaskSchedulerEngine(
    private val queueRepository: QueueRepository,
    private val taskRepository: TaskRepository,
    private val httpTransport: TaskHttpTransport,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val jitterRatio: Double = 0.05,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val logger = LoggerFactory.getLogger(TaskSchedulerEngine::class.java)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakeUpChannel = Channel<Unit>(Channel.CONFLATED)
    private val queueContexts = ConcurrentHashMap<String, QueueRuntimeContext>()

    @Volatile
    private var coordinatorJob: Job? = null
    private var lastMaintenanceAtMs: Long = 0L

    fun start() {
        if (coordinatorJob?.isActive == true) return
        logger.info("Iniciando VortexMQ TaskSchedulerEngine (Event-Driven + TokenBucket + CircuitBreaker + LeaseReaper)...")
        coordinatorJob = scope.launch {
            runCoordinatorLoop()
        }
        notifyWakeUp()
    }

    suspend fun stop() {
        logger.info("Parando VortexMQ TaskSchedulerEngine...")
        coordinatorJob?.cancelAndJoin()
        coordinatorJob = null
    }

    /**
     * Acorda imediatamente o loop do Scheduler. Operação O(1) lock-free via `Channel.CONFLATED`.
     */
    fun notifyWakeUp() {
        wakeUpChannel.trySend(Unit)
    }

    /**
     * Sincroniza os limites do Token Bucket e Circuit Breaker quando uma fila tem sua configuração atualizada via API.
     */
    fun onQueueUpdated(queue: Queue) {
        val ctx = queueContexts.computeIfAbsent(queue.name) {
            QueueRuntimeContext(queue, clock())
        }
        ctx.tokenBucket.updateRateLimits(queue.rateLimits, clock())
        ctx.circuitBreaker.updateConfig(queue.circuitBreakerConfig)
        notifyWakeUp()
    }

    fun onQueueDeleted(queueName: String) {
        queueContexts.remove(queueName)
        notifyWakeUp()
    }

    fun resetCircuitBreaker(queue: Queue) {
        val ctx = queueContexts.computeIfAbsent(queue.name) {
            QueueRuntimeContext(queue, clock())
        }
        ctx.circuitBreaker.reset()
        VortexEventHub.publish(
            type = "CIRCUIT_STATE_CHANGED",
            queueName = queue.name,
            message = "Circuit Breaker da fila '${queue.name}' resetado manualmente para CLOSED."
        )
        notifyWakeUp()
    }

    /**
     * Retorna estatísticas enriquecidas da fila combinando contadores do SQLite com estado em memória
     * (`inFlightCount`, `availableTokens` e `circuitBreaker`).
     */
    fun getEnrichedQueueStats(queue: Queue): QueueStats {
        val now = clock()
        val dbStats = taskRepository.getQueueStats(queue.name)
        val ctx = queueContexts.computeIfAbsent(queue.name) {
            QueueRuntimeContext(queue, now)
        }
        return dbStats.copy(
            inFlightCount = ctx.inFlightCount.get(),
            availableTokens = (Math.round(ctx.tokenBucket.peekAvailableTokens(now) * 100.0) / 100.0),
            circuitBreaker = ctx.circuitBreaker.snapshot(now)
        )
    }

    /**
     * Executa uma única passagem de escalonamento e recuperação de leases.
     */
    fun runSingleCycle(): Long {
        val now = clock()

        // 1. Manutenção periódica: Lease Reaper + Limpeza de Tombstones expiradas
        recoverExpiredLeases(now)
        if (now - lastMaintenanceAtMs >= 10_000L) {
            taskRepository.cleanupExpiredTombstones(now)
            lastMaintenanceAtMs = now
        }

        val queues = queueRepository.findAll()
        var earliestWakeUpAtMs = now + DEFAULT_IDLE_SLEEP_MS

        // 2. Para cada fila em estado RUNNING, despacha quantas tasks vencidas o CircuitBreaker, RateLimit e Concorrência permitirem
        for (queue in queues) {
            val ctx = queueContexts.computeIfAbsent(queue.name) {
                QueueRuntimeContext(queue, now)
            }
            ctx.tokenBucket.updateRateLimits(queue.rateLimits, now)
            ctx.circuitBreaker.updateConfig(queue.circuitBreakerConfig)

            if (queue.state != QueueState.RUNNING) {
                continue
            }

            while (true) {
                val maxConcurrent = queue.rateLimits.maxConcurrentDispatches
                val currentInFlight = ctx.inFlightCount.get()
                if (currentInFlight >= maxConcurrent) {
                    // Atingiu o teto de concorrência (Lei de Little): não puxa novas tasks até uma em voo terminar
                    break
                }

                // Verifica se há task elegível com scheduleTimeMs <= now antes de consultar CircuitBreaker e TokenBucket
                val nextTaskScheduleMs = taskRepository.findNextScheduledTimeForQueue(queue.name) ?: break
                if (nextTaskScheduleMs > now) {
                    earliestWakeUpAtMs = min(earliestWakeUpAtMs, nextTaskScheduleMs)
                    break
                }

                // Verifica o Circuit Breaker da fila (CLOSED / OPEN / HALF_OPEN)
                when (val cbPermission = ctx.circuitBreaker.tryAcquirePermission(now)) {
                    is CircuitPermission.Blocked -> {
                        earliestWakeUpAtMs = min(earliestWakeUpAtMs, now + cbPermission.waitMs)
                        break
                    }
                    is CircuitPermission.Allowed -> {
                        // Consultamos o Token Bucket:
                        val waitForTokenMs = ctx.tokenBucket.tryAcquireOrWaitMs(now)
                        if (waitForTokenMs > 0L) {
                            earliestWakeUpAtMs = min(earliestWakeUpAtMs, now + waitForTokenMs)
                            break
                        }

                        // Token adquirido e há vaga de concorrência -> Faz o Claim transacional da task
                        val claimedTask = taskRepository.claimNextDueTask(queue.name, now) ?: break
                        ctx.inFlightCount.incrementAndGet()

                        if (cbPermission.isProbe) {
                            VortexEventHub.publish(
                                type = "CIRCUIT_STATE_CHANGED",
                                queueName = queue.name,
                                taskName = claimedTask.taskName,
                                traceId = TraceContext.extractTraceId(claimedTask.traceparent),
                                message = "Circuit Breaker em HALF_OPEN: disparando task de sonda '${claimedTask.taskName}'..."
                            )
                        }

                        // Dispara a execução HTTP em uma coroutine dedicada de worker
                        scope.launch {
                            executeClaimedTask(queue, claimedTask, ctx)
                        }

                        // Se estamos em HALF_OPEN (apenas 1 sonda permitida), encerra o loop desta fila
                        if (cbPermission.isProbe) {
                            break
                        }
                    }
                }
            }
        }

        val nextGlobalScheduled = taskRepository.findNextScheduledTimeForRunningQueues()
        if (nextGlobalScheduled != null) {
            earliestWakeUpAtMs = min(earliestWakeUpAtMs, nextGlobalScheduled)
        }

        return (earliestWakeUpAtMs - clock()).coerceIn(1L, DEFAULT_IDLE_SLEEP_MS)
    }

    private suspend fun runCoordinatorLoop() {
        while (scope.isActive) {
            val sleepMs = try {
                runSingleCycle()
            } catch (e: Exception) {
                logger.error("Erro inesperado no ciclo do TaskSchedulerEngine: {}", e.message, e)
                500L
            }

            withTimeoutOrNull(sleepMs) {
                wakeUpChannel.receive()
            }
        }
    }

    private suspend fun executeClaimedTask(
        queueSnapshot: Queue,
        task: Task,
        ctx: QueueRuntimeContext
    ) {
        try {
            val latestQueue = queueRepository.findByName(task.queueName) ?: queueSnapshot
            val attemptTraceparent = TraceContext.createChildAttemptSpan(task.traceparent)
            val traceId = TraceContext.extractTraceId(attemptTraceparent)

            val result = httpTransport.executeTaskRequest(latestQueue, task, attemptTraceparent)
            val finishedAt = result.finishedAtMs

            val decision = RetryPolicyEvaluator.evaluate(
                retryConfig = latestQueue.retryConfig,
                statusCode = result.statusCode,
                currentAttemptCount = task.attemptCount,
                firstAttemptAtMs = task.firstAttemptAtMs ?: result.startedAtMs,
                nowMs = finishedAt,
                jitterRatio = jitterRatio
            )

            when (decision) {
                is RetryDecision.Succeeded -> {
                    val code = result.statusCode ?: 200
                    val attempt = TaskAttempt(
                        taskId = task.id,
                        queueName = task.queueName,
                        taskName = task.taskName,
                        attemptNumber = task.totalExecutionCount,
                        startedAtMs = result.startedAtMs,
                        finishedAtMs = finishedAt,
                        durationMs = result.durationMs,
                        statusCode = code,
                        responseSnippet = result.responseSnippet,
                        errorType = null,
                        errorMessage = null,
                        outcome = AttemptOutcome.SUCCESS,
                        nextScheduleTimeMs = null,
                        traceparent = attemptTraceparent
                    )
                    taskRepository.markSucceeded(task.id, code, finishedAt, attempt)
                    VortexMetricsRegistry.recordDispatchOutcome(AttemptOutcome.SUCCESS, result.durationMs)

                    val closedFromOpen = ctx.circuitBreaker.recordSuccess()
                    if (closedFromOpen) {
                        VortexEventHub.publish(
                            type = "CIRCUIT_STATE_CHANGED",
                            queueName = task.queueName,
                            taskName = task.taskName,
                            traceId = traceId,
                            message = "Sonda '${task.taskName}' sucedeu (HTTP $code)! Circuit Breaker da fila '${task.queueName}' voltou para CLOSED."
                        )
                    }

                    VortexEventHub.publish(
                        type = "TASK_SUCCEEDED",
                        queueName = task.queueName,
                        taskName = task.taskName,
                        traceId = traceId,
                        message = "Task '${task.taskName}' concluída com sucesso (HTTP $code em ${result.durationMs}ms)."
                    )
                }

                is RetryDecision.ScheduleRetry -> {
                    val errMsg = result.errorMessage ?: "Falha na tentativa ${task.attemptCount}"
                    val attempt = TaskAttempt(
                        taskId = task.id,
                        queueName = task.queueName,
                        taskName = task.taskName,
                        attemptNumber = task.totalExecutionCount,
                        startedAtMs = result.startedAtMs,
                        finishedAtMs = finishedAt,
                        durationMs = result.durationMs,
                        statusCode = result.statusCode,
                        responseSnippet = result.responseSnippet,
                        errorType = result.errorType ?: "EXECUTION_FAILED",
                        errorMessage = errMsg,
                        outcome = AttemptOutcome.RETRY_SCHEDULED,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        traceparent = attemptTraceparent
                    )
                    taskRepository.markRetryScheduled(
                        taskId = task.id,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        lastStatusCode = result.statusCode,
                        lastErrorMessage = "$errMsg (Retry #${decision.retryIndex + 1} agendado em +${decision.delayMs}ms)",
                        attempt = attempt
                    )
                    VortexMetricsRegistry.recordDispatchOutcome(AttemptOutcome.RETRY_SCHEDULED, result.durationMs)

                    val tripped = ctx.circuitBreaker.recordFailure(finishedAt)
                    if (tripped) {
                        VortexMetricsRegistry.recordCircuitBreakerTrip()
                        VortexEventHub.publish(
                            type = "CIRCUIT_STATE_CHANGED",
                            queueName = task.queueName,
                            taskName = task.taskName,
                            traceId = traceId,
                            message = "Circuit Breaker da fila '${task.queueName}' ABRIU (OPEN por ${latestQueue.circuitBreakerConfig.openDurationMs}ms) após atingir ${latestQueue.circuitBreakerConfig.failureThreshold} falhas consecutivas!"
                        )
                    }

                    VortexEventHub.publish(
                        type = "TASK_RETRY",
                        queueName = task.queueName,
                        taskName = task.taskName,
                        traceId = traceId,
                        message = "Task '${task.taskName}' falhou (tentativa #${task.attemptCount}). Backoff agendado para +${decision.delayMs}ms."
                    )
                }

                is RetryDecision.MoveToDeadLetter -> {
                    val baseError = result.errorMessage ?: "Falha na execução"
                    val finalReason = "$baseError — ${decision.reason}"
                    val attempt = TaskAttempt(
                        taskId = task.id,
                        queueName = task.queueName,
                        taskName = task.taskName,
                        attemptNumber = task.totalExecutionCount,
                        startedAtMs = result.startedAtMs,
                        finishedAtMs = finishedAt,
                        durationMs = result.durationMs,
                        statusCode = result.statusCode,
                        responseSnippet = result.responseSnippet,
                        errorType = result.errorType ?: "MAX_RETRIES_EXHAUSTED",
                        errorMessage = finalReason,
                        outcome = AttemptOutcome.MOVED_TO_DLQ,
                        nextScheduleTimeMs = null,
                        traceparent = attemptTraceparent
                    )
                    val deadTask = taskRepository.markDeadLetter(
                        taskId = task.id,
                        lastStatusCode = result.statusCode,
                        lastErrorMessage = finalReason,
                        completedAtMs = finishedAt,
                        attempt = attempt
                    )
                    VortexMetricsRegistry.recordDispatchOutcome(AttemptOutcome.MOVED_TO_DLQ, result.durationMs)

                    val tripped = ctx.circuitBreaker.recordFailure(finishedAt)
                    if (tripped) {
                        VortexMetricsRegistry.recordCircuitBreakerTrip()
                        VortexEventHub.publish(
                            type = "CIRCUIT_STATE_CHANGED",
                            queueName = task.queueName,
                            taskName = task.taskName,
                            traceId = traceId,
                            message = "Circuit Breaker da fila '${task.queueName}' ABRIU (OPEN por ${latestQueue.circuitBreakerConfig.openDurationMs}ms)!"
                        )
                    }

                    VortexEventHub.publish(
                        type = "TASK_DLQ",
                        queueName = task.queueName,
                        taskName = task.taskName,
                        traceId = traceId,
                        message = "Task '${task.taskName}' movida para DEAD_LETTER: ${decision.reason}"
                    )

                    val webhookUrl = latestQueue.deadLetterConfig.webhookUrl
                    if (!webhookUrl.isNullOrBlank() && deadTask != null) {
                        httpTransport.notifyDeadLetterWebhook(webhookUrl, latestQueue, deadTask, finalReason)
                    }
                }
            }
        } catch (e: Exception) {
            logger.error("Erro crítico ao processar retorno da task '{}': {}", task.id, e.message, e)
        } finally {
            ctx.inFlightCount.decrementAndGet()
            notifyWakeUp()
        }
    }

    /**
     * **Lease Reaper**: Recupera tasks que ficaram presas no estado `DISPATCHING` além do `leaseExpiresAtMs`.
     */
    private fun recoverExpiredLeases(nowMs: Long) {
        val expiredTasks = taskRepository.findExpiredLeases(nowMs)
        if (expiredTasks.isEmpty()) return

        for (task in expiredTasks) {
            val queue = queueRepository.findByName(task.queueName) ?: continue
            val startedAt = task.lastAttemptAtMs ?: task.createdAtMs
            val decision = RetryPolicyEvaluator.evaluate(
                retryConfig = queue.retryConfig,
                statusCode = null,
                currentAttemptCount = task.attemptCount,
                firstAttemptAtMs = task.firstAttemptAtMs ?: startedAt,
                nowMs = nowMs,
                jitterRatio = jitterRatio
            )

            val leaseMsg = "Lease de execução expirou (possível queda ou travamento do worker anterior)"

            when (decision) {
                is RetryDecision.ScheduleRetry -> {
                    val attempt = TaskAttempt(
                        taskId = task.id,
                        queueName = task.queueName,
                        taskName = task.taskName,
                        attemptNumber = task.totalExecutionCount,
                        startedAtMs = startedAt,
                        finishedAtMs = nowMs,
                        durationMs = (nowMs - startedAt).coerceAtLeast(0L),
                        statusCode = null,
                        responseSnippet = null,
                        errorType = "LEASE_EXPIRED",
                        errorMessage = leaseMsg,
                        outcome = AttemptOutcome.LEASE_EXPIRED,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        traceparent = task.traceparent
                    )
                    taskRepository.markRetryScheduled(
                        taskId = task.id,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        lastStatusCode = null,
                        lastErrorMessage = "$leaseMsg (Recuperada pelo Lease Reaper, retry em +${decision.delayMs}ms)",
                        attempt = attempt
                    )
                    VortexMetricsRegistry.recordDispatchOutcome(
                        AttemptOutcome.LEASE_EXPIRED,
                        (nowMs - startedAt).coerceAtLeast(0L)
                    )
                }

                is RetryDecision.MoveToDeadLetter -> {
                    val finalReason = "$leaseMsg — ${decision.reason}"
                    val attempt = TaskAttempt(
                        taskId = task.id,
                        queueName = task.queueName,
                        taskName = task.taskName,
                        attemptNumber = task.totalExecutionCount,
                        startedAtMs = startedAt,
                        finishedAtMs = nowMs,
                        durationMs = (nowMs - startedAt).coerceAtLeast(0L),
                        statusCode = null,
                        responseSnippet = null,
                        errorType = "LEASE_EXPIRED",
                        errorMessage = finalReason,
                        outcome = AttemptOutcome.MOVED_TO_DLQ,
                        nextScheduleTimeMs = null,
                        traceparent = task.traceparent
                    )
                    taskRepository.markDeadLetter(
                        taskId = task.id,
                        lastStatusCode = null,
                        lastErrorMessage = finalReason,
                        completedAtMs = nowMs,
                        attempt = attempt
                    )
                    VortexMetricsRegistry.recordDispatchOutcome(
                        AttemptOutcome.MOVED_TO_DLQ,
                        (nowMs - startedAt).coerceAtLeast(0L)
                    )
                }

                is RetryDecision.Succeeded -> Unit
            }
        }
    }

    companion object {
        private const val DEFAULT_IDLE_SLEEP_MS = 1_500L
    }
}
