package com.vortexmq.engine

import com.vortexmq.domain.model.AttemptOutcome
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.QueueStats
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.model.TaskState
import com.vortexmq.domain.policy.CronExpression
import com.vortexmq.domain.policy.RetryDecision
import com.vortexmq.domain.policy.RetryPolicyEvaluator
import com.vortexmq.domain.policy.TraceContext
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.ScheduleRepository
import com.vortexmq.port.TaskRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Estado em memória de cada fila gerenciado pelo motor de execução.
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
 *
 * Inclui **Graceful Shutdown com Drenagem de Voo (In-Flight Draining)**:
 * Ao invocar [stop], o motor interrompe a aquisição de novas tasks (`acceptingClaims = false`)
 * e aguarda até `drainTimeoutMs` para que todas as requisições HTTP já em andamento concluam
 * sua execução e persistam seu estado final no SQLite sem gerar *leases* órfãos.
 */
class TaskSchedulerEngine(
    private val queueRepository: QueueRepository,
    private val taskRepository: TaskRepository,
    private val httpTransport: TaskHttpTransport,
    private val scheduleRepository: ScheduleRepository? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val jitterRatio: Double = 0.05,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val retentionCompletedHours: Long = 168L,
    private val retentionDlqHours: Long = 720L
) {
    private val logger = LoggerFactory.getLogger(TaskSchedulerEngine::class.java)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val wakeUpChannel = Channel<Unit>(Channel.CONFLATED)
    private val queueContexts = ConcurrentHashMap<String, QueueRuntimeContext>()
    private val activeWorkerJobs = ConcurrentHashMap.newKeySet<Job>()

    @Volatile
    private var acceptingClaims: Boolean = true

    @Volatile
    private var coordinatorJob: Job? = null
    private var lastMaintenanceAtMs: Long = 0L
    private var lastRetentionPruneAtMs: Long = 0L

    fun isAcceptingClaims(): Boolean = acceptingClaims && (coordinatorJob?.isActive == true)

    fun start() {
        acceptingClaims = true
        if (coordinatorJob?.isActive == true) return
        logger.info("Iniciando VortexMQ TaskSchedulerEngine (Event-Driven + TokenBucket + CircuitBreaker + LeaseReaper)...")
        coordinatorJob = scope.launch {
            runCoordinatorLoop()
        }
        notifyWakeUp()
    }

    /**
     * Executa o **Graceful Shutdown com In-Flight Draining**:
     * 1. Bloqueia a aquisição de novas tasks (`acceptingClaims = false`).
     * 2. Encerra o loop coordenador.
     * 3. Aguarda até [drainTimeoutMs] para que todas as coroutines de workers HTTP em voo (`activeWorkerJobs`)
     *    finalizem e gravem o resultado no banco.
     *
     * @return Quantidade de tasks que ainda estavam em voo no início do drain.
     */
    suspend fun stop(drainTimeoutMs: Long = 10_000L): Int {
        logger.info("Iniciando Graceful Shutdown do TaskSchedulerEngine...")
        acceptingClaims = false
        coordinatorJob?.cancelAndJoin()
        coordinatorJob = null

        val jobsSnapshot = activeWorkerJobs.toList()
        if (jobsSnapshot.isNotEmpty()) {
            logger.info(
                "Graceful Drain: aguardando {} requisição(ões) HTTP em voo concluírem (timeout={}ms)...",
                jobsSnapshot.size,
                drainTimeoutMs
            )
            withTimeoutOrNull(drainTimeoutMs) {
                jobsSnapshot.joinAll()
            }
        }
        return jobsSnapshot.size
    }

    fun totalInFlightCount(): Int = queueContexts.values.sumOf { it.inFlightCount.get() }

    /**
     * Acorda imediatamente o loop do Scheduler. Operação O(1) lock-free via `Channel.CONFLATED`.
     */
    fun notifyWakeUp() {
        wakeUpChannel.trySend(Unit)
    }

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
        if (!acceptingClaims) return DEFAULT_IDLE_SLEEP_MS
        val now = clock()

        // 1. Periodic maintenance: Lease Reaper, expired Tombstones, and retention pruning
        recoverExpiredLeases(now)
        if (now - lastMaintenanceAtMs >= 10_000L) {
            taskRepository.cleanupExpiredTombstones(now)
            lastMaintenanceAtMs = now
        }
        if (now - lastRetentionPruneAtMs >= 60_000L && (retentionCompletedHours > 0L || retentionDlqHours > 0L)) {
            val completedCutoff = retentionCompletedHours.takeIf { it > 0L }?.let { now - it * 3_600_000L }
            val dlqCutoff = retentionDlqHours.takeIf { it > 0L }?.let { now - it * 3_600_000L }
            val pruned = taskRepository.pruneCompletedTasks(completedCutoff, dlqCutoff)
            if (pruned > 0) {
                logger.info("Retention pruning removed {} expired terminal task(s).", pruned)
            }
            lastRetentionPruneAtMs = now
        }

        val queues = queueRepository.findAll()
        var earliestWakeUpAtMs = now + DEFAULT_IDLE_SLEEP_MS

        // 1.5 Trigger due recurring Cron schedules before dispatching tasks
        val nextScheduleWakeMs = processDueSchedules(now, queues)
        if (nextScheduleWakeMs != null) {
            earliestWakeUpAtMs = min(earliestWakeUpAtMs, nextScheduleWakeMs)
        }

        // 2. Para cada fila em estado RUNNING, despacha quantas tasks vencidas o CircuitBreaker, RateLimit e Concorrência permitirem
        for (queue in queues) {
            if (!acceptingClaims) break

            val ctx = queueContexts.computeIfAbsent(queue.name) {
                QueueRuntimeContext(queue, now)
            }
            ctx.tokenBucket.updateRateLimits(queue.rateLimits, now)
            ctx.circuitBreaker.updateConfig(queue.circuitBreakerConfig)

            if (queue.state != QueueState.RUNNING) {
                continue
            }

            while (acceptingClaims) {
                val maxConcurrent = queue.rateLimits.maxConcurrentDispatches
                val currentInFlight = ctx.inFlightCount.get()
                if (currentInFlight >= maxConcurrent) {
                    break
                }

                val nextTaskScheduleMs = taskRepository.findNextScheduledTimeForQueue(queue.name) ?: break
                if (nextTaskScheduleMs > now) {
                    earliestWakeUpAtMs = min(earliestWakeUpAtMs, nextTaskScheduleMs)
                    break
                }

                when (val cbPermission = ctx.circuitBreaker.tryAcquirePermission(now)) {
                    is CircuitPermission.Blocked -> {
                        earliestWakeUpAtMs = min(earliestWakeUpAtMs, now + cbPermission.waitMs)
                        break
                    }
                    is CircuitPermission.Allowed -> {
                        val waitForTokenMs = ctx.tokenBucket.tryAcquireOrWaitMs(now)
                        if (waitForTokenMs > 0L) {
                            earliestWakeUpAtMs = min(earliestWakeUpAtMs, now + waitForTokenMs)
                            break
                        }

                        // Faz o Claim transacional ordenando por (priority DESC, scheduleTimeMs ASC)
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

                        // Dispara a execução HTTP em uma coroutine rastreada por activeWorkerJobs (para Graceful Drain)
                        lateinit var workerJob: Job
                        workerJob = scope.launch {
                            try {
                                executeClaimedTask(queue, claimedTask, ctx)
                            } finally {
                                activeWorkerJobs.remove(workerJob)
                            }
                        }
                        activeWorkerJobs.add(workerJob)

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
        while (scope.isActive && acceptingClaims) {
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
                jitterRatio = jitterRatio,
                retryAfterMs = result.retryAfterMs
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
                    val retryNote = if (decision.honoredRetryAfterHeader) {
                        "Retry-After cooperativo honrado: +${decision.delayMs}ms"
                    } else {
                        "Retry #${decision.retryIndex + 1} agendado em +${decision.delayMs}ms"
                    }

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
                        errorMessage = "$errMsg ($retryNote)",
                        outcome = AttemptOutcome.RETRY_SCHEDULED,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        traceparent = attemptTraceparent
                    )
                    taskRepository.markRetryScheduled(
                        taskId = task.id,
                        nextScheduleTimeMs = decision.nextScheduleTimeMs,
                        lastStatusCode = result.statusCode,
                        lastErrorMessage = "$errMsg ($retryNote)",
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
                        message = "Task '${task.taskName}' falhou (tentativa #${task.attemptCount}). $retryNote."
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

    private fun processDueSchedules(nowMs: Long, queues: List<Queue>): Long? {
        val repo = scheduleRepository ?: return null
        val queueByName = queues.associateBy { it.name }
        val dueSchedules = repo.findDueActiveSchedules(nowMs)

        for (schedule in dueSchedules) {
            val parsedCron = runCatching { CronExpression.parse(schedule.cronExpression) }.getOrNull() ?: continue
            val zone = runCatching { CronExpression.parseZone(schedule.timezone) }.getOrNull() ?: continue
            val nextRunAtMs = parsedCron.nextRunAfter(nowMs, zone)

            val queue = queueByName[schedule.queueName]
            if (queue == null) {
                repo.markExecuted(schedule.name, nowMs, nextRunAtMs, schedule.lastTaskId)
                continue
            }

            val slotId = schedule.nextRunAtMs / 1_000L
            val taskName = "sched-${schedule.name}-$slotId".take(128)
            val task = Task(
                id = "${queue.name}:$taskName",
                queueName = queue.name,
                taskName = taskName,
                state = TaskState.SCHEDULED,
                httpRequest = schedule.httpRequest,
                priority = schedule.priority,
                scheduleTimeMs = nowMs,
                dispatchDeadlineMs = schedule.dispatchDeadlineMs,
                traceparent = TraceContext.normalizeOrCreate(null),
                createdAtMs = nowMs
            )

            var createdTaskId: String? = schedule.lastTaskId
            try {
                val created = taskRepository.createWithTombstone(task, queue.tombstoneTtlMs, nowMs)
                createdTaskId = created.id
                VortexEventHub.publish(
                    type = "SCHEDULE_TRIGGERED",
                    queueName = queue.name,
                    taskName = created.taskName,
                    traceId = TraceContext.extractTraceId(created.traceparent),
                    message = "Cron schedule '${schedule.name}' enqueued task '${created.taskName}'."
                )
            } catch (_: TaskAlreadyExistsException) {
                // Idempotent slot already enqueued
            } catch (e: Exception) {
                logger.warn("Failed to enqueue task for schedule '{}': {}", schedule.name, e.message)
            }

            repo.markExecuted(schedule.name, nowMs, nextRunAtMs, createdTaskId)
        }

        return repo.findNextActiveRunTimeMs()
    }

    companion object {
        private const val DEFAULT_IDLE_SLEEP_MS = 1_500L
    }
}
