package com.vortexmq.engine

import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskState
import com.vortexmq.domain.policy.RetryDecision
import com.vortexmq.domain.policy.RetryPolicyEvaluator
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AdvancedBackendRefinementsTest {

    private lateinit var tempDbFile: File
    private lateinit var queueRepository: SqliteQueueRepository
    private lateinit var taskRepository: SqliteTaskRepository

    @BeforeTest
    fun setup() {
        tempDbFile = File.createTempFile("vortexmq-refinements-", ".db")
        val (db, _) = DatabaseFactory.init("jdbc:sqlite:${tempDbFile.absolutePath}")
        queueRepository = SqliteQueueRepository(db)
        taskRepository = SqliteTaskRepository(db)
    }

    @AfterTest
    fun tearDown() {
        tempDbFile.delete()
        File("${tempDbFile.absolutePath}-wal").delete()
        File("${tempDbFile.absolutePath}-shm").delete()
    }

    @Test
    fun `deve honrar Retry-After cooperativo quando maior que Exponential Backoff e aplicar Fail-Fast em nonRetryableStatusCodes`() {
        val config = RetryConfig(
            maxAttempts = 5,
            minBackoffMs = 1_000L,
            maxBackoffMs = 60_000L,
            maxDoublings = 3,
            nonRetryableStatusCodes = listOf(400, 422),
            respectRetryAfterHeader = true
        )
        val t0 = 1_000_000L

        // 1. Worker retorna HTTP 429 Too Many Requests com Retry-After: 8s (8000ms > 1000ms do 1º backoff)
        val retryAfterDecision = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 429,
            currentAttemptCount = 1,
            firstAttemptAtMs = t0,
            nowMs = t0 + 50,
            jitterRatio = 0.0,
            retryAfterMs = 8_000L
        )
        assertIs<RetryDecision.ScheduleRetry>(retryAfterDecision)
        assertTrue(retryAfterDecision.honoredRetryAfterHeader)
        assertEquals(8_000L, retryAfterDecision.delayMs)

        // 2. Worker retorna HTTP 422 Unprocessable Entity (listado em nonRetryableStatusCodes) -> Fail-Fast direto para DLQ na 1ª tentativa!
        val failFastDecision = RetryPolicyEvaluator.evaluate(
            retryConfig = config,
            statusCode = 422,
            currentAttemptCount = 1,
            firstAttemptAtMs = t0,
            nowMs = t0 + 50,
            jitterRatio = 0.0
        )
        assertIs<RetryDecision.MoveToDeadLetter>(failFastDecision)
        assertTrue(failFastDecision.reason.contains("Fail-Fast"))
    }

    @Test
    fun `deve priorizar tasks com maior priority quando multiplas tasks ja venceram sob contencao`() {
        val now = 2_000_000L
        val q = queueRepository.create(
            Queue(name = "priority-queue", createdAtMs = now, updatedAtMs = now)
        )

        // Enfileira 3 tasks já vencidas (scheduleTimeMs <= now) com diferentes prioridades:
        val lowTask = Task(
            id = Task.buildId(q.name, "low-batch-report"),
            queueName = q.name,
            taskName = "low-batch-report",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker"),
            priority = Task.PRIORITY_LOW, // -10
            scheduleTimeMs = now - 500L, // Criada antes!
            createdAtMs = now - 500L
        )
        val normalTask = Task(
            id = Task.buildId(q.name, "normal-email"),
            queueName = q.name,
            taskName = "normal-email",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker"),
            priority = Task.PRIORITY_NORMAL, // 0
            scheduleTimeMs = now - 200L,
            createdAtMs = now - 200L
        )
        val criticalTask = Task(
            id = Task.buildId(q.name, "critical-otp-code"),
            queueName = q.name,
            taskName = "critical-otp-code",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker"),
            priority = Task.PRIORITY_CRITICAL, // 20
            scheduleTimeMs = now, // Chegou por último, mas já está vencida (<= now) e é CRITICAL!
            createdAtMs = now
        )

        taskRepository.createWithTombstone(lowTask, 60_000L, now)
        taskRepository.createWithTombstone(normalTask, 60_000L, now)
        taskRepository.createWithTombstone(criticalTask, 60_000L, now)

        // O Dispatcher deve puxar na ordem: CRITICAL (20) -> NORMAL (0) -> LOW (-10)
        val firstClaimed = taskRepository.claimNextDueTask(q.name, now)!!
        val secondClaimed = taskRepository.claimNextDueTask(q.name, now)!!
        val thirdClaimed = taskRepository.claimNextDueTask(q.name, now)!!

        assertEquals("critical-otp-code", firstClaimed.taskName)
        assertEquals("normal-email", secondClaimed.taskName)
        assertEquals("low-batch-report", thirdClaimed.taskName)
    }

    @Test
    fun `deve aguardar requisicoes in-flight terminarem durante Graceful Shutdown Drain`() = runBlocking {
        val now = 3_000_000L
        queueRepository.create(Queue(name = "drain-queue", createdAtMs = now, updatedAtMs = now))

        val task = Task(
            id = Task.buildId("drain-queue", "slow-payment-1"),
            queueName = "drain-queue",
            taskName = "slow-payment-1",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker"),
            scheduleTimeMs = now,
            createdAtMs = now
        )
        taskRepository.createWithTombstone(task, 60_000L, now)

        val requestStarted = CompletableDeferred<Unit>()
        val mockTransport = object : TaskHttpTransport {
            override suspend fun executeTaskRequest(task: Task): HttpExecutionResult {
                requestStarted.complete(Unit)
                delay(180L) // Simula chamada HTTP demorando 180ms durante o shutdown
                return HttpExecutionResult(now, now + 180L, 180L, 200, "OK", null, null)
            }

            override suspend fun notifyDeadLetterWebhook(webhookUrl: String, queue: Queue, task: Task, finalReason: String) {}
        }

        val engine = TaskSchedulerEngine(
            queueRepository = queueRepository,
            taskRepository = taskRepository,
            httpTransport = mockTransport,
            clock = { now }
        )

        engine.runSingleCycle()
        requestStarted.await()

        // No meio da chamada HTTP, invocamos stop(drainTimeoutMs = 3000L)
        val drainedCount = engine.stop(drainTimeoutMs = 3_000L)
        assertEquals(1, drainedCount)

        // Ao retornar do stop(), a task em voo deve ter terminado e sido gravada como SUCCEEDED (não ficou presa em DISPATCHING!)
        val finalTask = taskRepository.findByQueueAndName("drain-queue", "slow-payment-1")!!
        assertEquals(TaskState.SUCCEEDED, finalTask.state)
    }
}
