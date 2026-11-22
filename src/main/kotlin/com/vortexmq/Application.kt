package com.vortexmq

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.api.routes.mockWorkerRoutes
import com.vortexmq.api.routes.observabilityRoutes
import com.vortexmq.api.routes.queueRoutes
import com.vortexmq.api.routes.taskRoutes
import com.vortexmq.domain.model.CircuitBreakerConfig
import com.vortexmq.domain.model.DeadLetterConfig
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.InvalidTaskStateException
import com.vortexmq.domain.model.PushAuthConfig
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueAlreadyExistsException
import com.vortexmq.domain.model.QueueNotFoundException
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.RateLimits
import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskNotFoundException
import com.vortexmq.engine.KtorHttpTaskExecutor
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.TaskRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("com.vortexmq.Application")

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val dbUrl = System.getenv("VORTEXMQ_DB_URL") ?: "jdbc:sqlite:./vortexmq.db"

    val (database, dataSource) = DatabaseFactory.init(dbUrl)
    val queueRepository = SqliteQueueRepository(database)
    val taskRepository = SqliteTaskRepository(database)

    seedInitialQueuesIfEmpty(queueRepository, port)

    val httpClient = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 600_000L
            connectTimeoutMillis = 10_000L
            socketTimeoutMillis = 600_000L
        }
        expectSuccess = false // O próprio VortexMQ avalia status 2xx vs 4xx/5xx no RetryPolicyEvaluator
    }

    val httpExecutor = KtorHttpTaskExecutor(httpClient)
    val schedulerEngine = TaskSchedulerEngine(
        queueRepository = queueRepository,
        taskRepository = taskRepository,
        httpTransport = httpExecutor
    )

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureVortexMqModule(
            queueRepository = queueRepository,
            taskRepository = taskRepository,
            schedulerEngine = schedulerEngine,
            autoStartScheduler = true
        )

        environment.monitor.subscribe(ApplicationStopped) {
            runBlocking {
                schedulerEngine.stop()
            }
            httpClient.close()
            dataSource.close()
        }
    }.start(wait = true)
}

fun Application.configureVortexMqModule(
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    autoStartScheduler: Boolean = true
) {
    install(ContentNegotiation) {
        json(
            Json {
                prettyPrint = true
                isLenient = true
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
        )
    }

    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("traceparent")
        anyHost()
    }

    install(StatusPages) {
        exception<QueueAlreadyExistsException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiErrorResponse("QUEUE_ALREADY_EXISTS", 409, cause.message)
            )
        }
        exception<TaskAlreadyExistsException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiErrorResponse("TASK_ALREADY_EXISTS_TOMBSTONE", 409, cause.message)
            )
        }
        exception<QueueNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ApiErrorResponse("QUEUE_NOT_FOUND", 404, cause.message)
            )
        }
        exception<TaskNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ApiErrorResponse("TASK_NOT_FOUND", 404, cause.message)
            )
        }
        exception<InvalidTaskStateException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiErrorResponse("INVALID_TASK_STATE", 409, cause.message)
            )
        }
        exception<DomainValidationException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("VALIDATION_ERROR", 400, cause.message)
            )
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("BAD_REQUEST", 400, cause.message ?: "Parâmetros inválidos")
            )
        }
        exception<Throwable> { call, cause ->
            logger.error("Erro não tratado na requisição:", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiErrorResponse("INTERNAL_ERROR", 500, cause.message ?: "Erro interno no servidor")
            )
        }
    }

    routing {
        get("/api/v1/health") {
            call.respond(
                HttpStatusCode.OK,
                mapOf(
                    "service" to "VortexMQ",
                    "status" to "UP",
                    "engine" to "EventDriven-TokenBucket-CircuitBreaker-HMAC-W3CTrace-LeaseReaper",
                    "timestampMs" to System.currentTimeMillis().toString()
                )
            )
        }

        queueRoutes(queueRepository, taskRepository, schedulerEngine)
        taskRoutes(queueRepository, taskRepository, schedulerEngine)
        mockWorkerRoutes(queueRepository)
        observabilityRoutes(queueRepository, schedulerEngine)

        // Dashboard Web UI embutido em /
        staticResources("/", "static", index = "index.html")
    }

    if (autoStartScheduler) {
        schedulerEngine.start()
    }
}

private fun seedInitialQueuesIfEmpty(queueRepository: QueueRepository, port: Int) {
    if (queueRepository.findAll().isNotEmpty()) return
    val now = System.currentTimeMillis()
    val defaultWebhook = "http://localhost:$port/api/v1/mock-dlq-webhook"

    queueRepository.create(
        Queue(
            name = "payments-push",
            state = QueueState.RUNNING,
            rateLimits = RateLimits(
                maxDispatchesPerSecond = 5.0,
                maxBurstSize = 5,
                maxConcurrentDispatches = 3
            ),
            retryConfig = RetryConfig(
                maxAttempts = 4,
                maxRetryDurationMs = null,
                minBackoffMs = 1_000L,
                maxBackoffMs = 16_000L,
                maxDoublings = 2
            ),
            circuitBreakerConfig = CircuitBreakerConfig(
                enabled = true,
                failureThreshold = 4,
                openDurationMs = 12_000L
            ),
            pushAuthConfig = PushAuthConfig(
                hmacSecret = "vortex-hmac-secret-payments-2026"
            ),
            deadLetterConfig = DeadLetterConfig(webhookUrl = defaultWebhook),
            tombstoneTtlMs = 3_600_000L,
            createdAtMs = now,
            updatedAtMs = now
        )
    )

    queueRepository.create(
        Queue(
            name = "webhooks-high-throughput",
            state = QueueState.RUNNING,
            rateLimits = RateLimits(
                maxDispatchesPerSecond = 25.0,
                maxBurstSize = 20,
                maxConcurrentDispatches = 10
            ),
            retryConfig = RetryConfig(
                maxAttempts = 6,
                maxRetryDurationMs = 120_000L,
                minBackoffMs = 500L,
                maxBackoffMs = 30_000L,
                maxDoublings = 3
            ),
            circuitBreakerConfig = CircuitBreakerConfig(
                enabled = true,
                failureThreshold = 6,
                openDurationMs = 15_000L
            ),
            pushAuthConfig = PushAuthConfig(
                hmacSecret = "vortex-hmac-secret-webhooks-2026"
            ),
            deadLetterConfig = DeadLetterConfig(webhookUrl = defaultWebhook),
            tombstoneTtlMs = 1_800_000L,
            createdAtMs = now + 1,
            updatedAtMs = now + 1
        )
    )
}
