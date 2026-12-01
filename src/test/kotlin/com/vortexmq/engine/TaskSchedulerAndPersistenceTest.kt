package com.vortexmq.engine

import com.vortexmq.domain.model.DeadLetterConfig
import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.RateLimits
import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskState
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TaskSchedulerAndPersistenceTest {

    private lateinit var tempDbFile: File
    private lateinit var queueRepository: SqliteQueueRepository
    private lateinit var taskRepository: SqliteTaskRepository
    private val fakeClock = AtomicLong(1_000_000L)

    @BeforeTest
    fun setup() {
        tempDbFile = File.createTempFile("vortexmq-test-", ".db")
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
    fun `deve impedir criacao duplicada via Tombstone mesmo apos conclusao e permitir apos expirar TTL`() {
        val now = fakeClock.get()
        val queue = queueRepository.create(
            Queue(
                name = "billing",
                tombstoneTtlMs = 60_000L,
                createdAtMs = now,
                updatedAtMs = now
            )
        )

        val task1 = Task(
            id = Task.buildId(queue.name, "invoice-99"),
            queueName = queue.name,
            taskName = "invoice-99",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker", body = "{}"),
            scheduleTimeMs = now,
            createdAtMs = now
        )

        taskRepository.createWithTombstone(task1, queue.tombstoneTtlMs, now)

        // Tentar recriar 'invoice-99' 5 segundos depois deve lançar TaskAlreadyExistsException (409 Conflict)
        assertFailsWith<TaskAlreadyExistsException> {
            taskRepository.createWithTombstone(task1, queue.tombstoneTtlMs, now + 5_000L)
        }

        // Mesmo que a task seja cancelada, a Tombstone continua protegendo a janela de 60s
        taskRepository.cancelTask(queue.name, "invoice-99", now + 10_000L)
        assertFailsWith<TaskAlreadyExistsException> {
            taskRepository.createWithTombstone(task1, queue.tombstoneTtlMs, now + 20_000L)
        }

        // Após expirar o TTL da Tombstone (now + 61_000L), o nome 'invoice-99' pode ser reutilizado
        val recreated = taskRepository.createWithTombstone(task1, queue.tombstoneTtlMs, now + 61_000L)
        assertEquals(TaskState.SCHEDULED, recreated.state)
    }

    @Test
    fun `deve executar task com falha temporaria, aplicar Exponential Backoff e suceder na 3a tentativa`() = runBlocking {
        val t0 = fakeClock.get()
        queueRepository.create(
            Queue(
                name = "orders",
                rateLimits = RateLimits(maxDispatchesPerSecond = 50.0, maxBurstSize = 10, maxConcurrentDispatches = 5),
                retryConfig = RetryConfig(maxAttempts = 4, minBackoffMs = 1_000L, maxBackoffMs = 10_000L, maxDoublings = 2),
                createdAtMs = t0,
                updatedAtMs = t0
            )
        )

        // Transport simulado: falha nas 2 primeiras execuções com HTTP 503 e retorna HTTP 200 na 3ª
        var calls = 0
        val mockTransport = object : TaskHttpTransport {
            override suspend fun executeTaskRequest(task: Task): HttpExecutionResult {
                calls++
                val now = fakeClock.get()
                val status = if (calls <= 2) 503 else 200
                return HttpExecutionResult(
                    startedAtMs = now,
                    finishedAtMs = now + 50L,
                    durationMs = 50L,
                    statusCode = status,
                    responseSnippet = if (status == 200) "OK" else "Service Unavailable",
                    errorType = if (status == 200) null else "HTTP_503",
                    errorMessage = if (status == 200) null else "Worker retornou 503"
                )
            }

            override suspend fun notifyDeadLetterWebhook(webhookUrl: String, queue: Queue, task: Task, finalReason: String) {}
        }

        val engine = TaskSchedulerEngine(
            queueRepository = queueRepository,
            taskRepository = taskRepository,
            httpTransport = mockTransport,
            clock = { fakeClock.get() },
            jitterRatio = 0.0
        )

        val task = Task(
            id = Task.buildId("orders", "ord-1"),
            queueName = "orders",
            taskName = "ord-1",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/worker"),
            scheduleTimeMs = t0,
            createdAtMs = t0
        )
        taskRepository.createWithTombstone(task, 60_000L, t0)

        // 1ª execução em t0 -> falha com 503 -> reagenda para (t0 + 50) + 1000ms
        engine.runSingleCycle()
        waitForTaskState("orders", "ord-1", TaskState.SCHEDULED, expectedAttempts = 1)
        val afterFirst = taskRepository.findByQueueAndName("orders", "ord-1")!!
        assertEquals(t0 + 50L + 1_000L, afterFirst.scheduleTimeMs)

        // Avança o relógio para a 2ª tentativa -> falha com 503 -> reagenda com +2000ms (2º passo exponencial)
        fakeClock.set(afterFirst.scheduleTimeMs)
        engine.runSingleCycle()
        waitForTaskState("orders", "ord-1", TaskState.SCHEDULED, expectedAttempts = 2)
        val afterSecond = taskRepository.findByQueueAndName("orders", "ord-1")!!
        assertEquals(afterFirst.scheduleTimeMs + 50L + 2_000L, afterSecond.scheduleTimeMs)

        // Avança o relógio para a 3ª tentativa -> retorna HTTP 200 -> SUCCEEDED!
        fakeClock.set(afterSecond.scheduleTimeMs)
        engine.runSingleCycle()
        waitForTaskState("orders", "ord-1", TaskState.SUCCEEDED, expectedAttempts = 3)

        val attempts = taskRepository.findAttemptsByTask(task.id)
        assertEquals(3, attempts.size)
        assertEquals(503, attempts[0].statusCode)
        assertEquals(503, attempts[1].statusCode)
        assertEquals(200, attempts[2].statusCode)
    }

    @Test
    fun `deve mover para DEAD_LETTER ao esgotar tentativas, acionar Webhook DLQ e permitir Replay`() = runBlocking {
        val t0 = fakeClock.get()
        queueRepository.create(
            Queue(
                name = "critical-webhooks",
                rateLimits = RateLimits(maxDispatchesPerSecond = 50.0, maxBurstSize = 10, maxConcurrentDispatches = 5),
                retryConfig = RetryConfig(maxAttempts = 2, minBackoffMs = 500L, maxBackoffMs = 5_000L, maxDoublings = 2),
                deadLetterConfig = DeadLetterConfig(webhookUrl = "http://localhost:8080/dlq-hook"),
                createdAtMs = t0,
                updatedAtMs = t0
            )
        )

        var shouldSucceed = false
        val dlqNotifications = CopyOnWriteArrayList<String>()

        val mockTransport = object : TaskHttpTransport {
            override suspend fun executeTaskRequest(task: Task): HttpExecutionResult {
                val now = fakeClock.get()
                val code = if (shouldSucceed) 200 else 500
                return HttpExecutionResult(
                    startedAtMs = now,
                    finishedAtMs = now + 20L,
                    durationMs = 20L,
                    statusCode = code,
                    responseSnippet = null,
                    errorType = if (code == 200) null else "HTTP_500",
                    errorMessage = if (code == 200) null else "Internal Server Error"
                )
            }

            override suspend fun notifyDeadLetterWebhook(
                webhookUrl: String,
                queue: Queue,
                task: Task,
                finalReason: String
            ) {
                dlqNotifications.add("${task.id}:$webhookUrl")
            }
        }

        val engine = TaskSchedulerEngine(
            queueRepository = queueRepository,
            taskRepository = taskRepository,
            httpTransport = mockTransport,
            clock = { fakeClock.get() },
            jitterRatio = 0.0
        )

        val task = Task(
            id = Task.buildId("critical-webhooks", "hook-77"),
            queueName = "critical-webhooks",
            taskName = "hook-77",
            state = TaskState.SCHEDULED,
            httpRequest = HttpRequestSpec(HttpMethodType.POST, "http://localhost:8080/target"),
            scheduleTimeMs = t0,
            createdAtMs = t0
        )
        taskRepository.createWithTombstone(task, 60_000L, t0)

        // Tentativa 1 falha -> reagenda
        engine.runSingleCycle()
        waitForTaskState("critical-webhooks", "hook-77", TaskState.SCHEDULED, expectedAttempts = 1)

        // Tentativa 2 falha -> atinge maxAttempts=2 -> vai para DEAD_LETTER e dispara webhook!
        fakeClock.addAndGet(1_000L)
        engine.runSingleCycle()
        waitForTaskState("critical-webhooks", "hook-77", TaskState.DEAD_LETTER, expectedAttempts = 2)

        assertEquals(1, dlqNotifications.size)
        assertTrue(dlqNotifications.first().contains("critical-webhooks:hook-77"))

        // Agora o serviço de destino voltou a funcionar (shouldSucceed = true) e fazemos Replay da DLQ!
        shouldSucceed = true
        fakeClock.addAndGet(5_000L)
        val replayed = taskRepository.replayTask("critical-webhooks", "hook-77", fakeClock.get())
        assertNotNull(replayed)
        assertEquals(TaskState.SCHEDULED, replayed.state)
        assertEquals(0, replayed.attemptCount)
        assertEquals(2, replayed.totalExecutionCount) // Preserva a contagem histórica acumulada!

        engine.runSingleCycle()
        waitForTaskState("critical-webhooks", "hook-77", TaskState.SUCCEEDED, expectedAttempts = 1)

        val finalTask = taskRepository.findByQueueAndName("critical-webhooks", "hook-77")!!
        assertEquals(3, finalTask.totalExecutionCount)
        assertEquals(3, taskRepository.findAttemptsByTask(finalTask.id).size)
    }

    private suspend fun waitForTaskState(
        queueName: String,
        taskName: String,
        expectedState: TaskState,
        expectedAttempts: Int
    ) {
        repeat(100) {
            val current = taskRepository.findByQueueAndName(queueName, taskName)
            if (current != null && current.state == expectedState && current.attemptCount == expectedAttempts) {
                return
            }
            delay(15L)
        }
        val final = taskRepository.findByQueueAndName(queueName, taskName)
        assertEquals(expectedState, final?.state, "Estado da task não convergiu a tempo")
        assertEquals(expectedAttempts, final?.attemptCount, "Contagem de tentativas não convergiu a tempo")
    }
}
