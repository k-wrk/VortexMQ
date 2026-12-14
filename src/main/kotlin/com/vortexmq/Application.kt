// SPDX-License-Identifier: Apache-2.0
package com.vortexmq

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.api.routes.authAndApiKeyRoutes
import com.vortexmq.api.routes.mockWorkerRoutes
import com.vortexmq.api.routes.observabilityRoutes
import com.vortexmq.api.routes.openApiRoutes
import com.vortexmq.api.routes.queueRoutes
import com.vortexmq.api.routes.scheduleRoutes
import com.vortexmq.api.routes.taskRoutes
import com.vortexmq.config.VortexConfig
import com.vortexmq.config.VortexMode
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
import com.vortexmq.domain.model.ScheduleAlreadyExistsException
import com.vortexmq.domain.model.ScheduleNotFoundException
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskNotFoundException
import com.vortexmq.engine.KtorHttpTaskExecutor
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteScheduleRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.ScheduleRepository
import com.vortexmq.port.TaskRepository
import com.vortexmq.security.AdminSessionRepository
import com.vortexmq.security.ApiKeyRepository
import com.vortexmq.security.LoginRateLimiter
import com.vortexmq.security.SecretCipher
import com.vortexmq.security.SqliteAdminSessionRepository
import com.vortexmq.security.SqliteApiKeyRepository
import com.vortexmq.security.TargetUrlValidator
import com.vortexmq.security.VortexApiKeyAuth
import com.vortexmq.security.VortexRequestSizeLimit
import com.vortexmq.security.VortexSecurityHeaders
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Dns
import java.net.UnknownHostException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.net.URI
import java.util.UUID

private val logger = LoggerFactory.getLogger("com.vortexmq.Application")

@Serializable
data class AuthStatusResponse(
    val authEnabled: Boolean,
    val dashboardLoginEnabled: Boolean = false,
    val dashboardEnabled: Boolean = true,
    val demoMode: Boolean,
    val mode: String,
    val version: String
)

fun main() {
    val config = VortexConfig.fromEnvironment()
    logger.info("Starting VortexMQ v{} ({})", VortexConfig.VERSION, config.sanitizedSummary())

    val (database, dataSource) = DatabaseFactory.init(config.dbUrl)
    val secretCipher = SecretCipher(config.encryptionKey)
    if (config.mode == VortexMode.PRODUCTION && !secretCipher.enabled) {
        logger.warn("VORTEXMQ_ENCRYPTION_KEY is not set: queue hmac_secret/bearer_token values will be stored unencrypted in SQLite.")
    }
    val queueRepository = SqliteQueueRepository(database, secretCipher)
    val taskRepository = SqliteTaskRepository(database)
    val scheduleRepository = SqliteScheduleRepository(database)
    val adminSessionRepository = SqliteAdminSessionRepository(database)
    val apiKeyRepository = SqliteApiKeyRepository(database)

    if (config.demoMode) {
        logger.warn("DEMO MODE is enabled: seeding sample queues and exposing /api/v1/mock-worker endpoints.")
        seedInitialQueuesIfEmpty(queueRepository, config.port)
    }

    val urlValidator = TargetUrlValidator(config)
    val httpClient = HttpClient(OkHttp) {
        followRedirects = false
        engine {
            config {
                followRedirects(false)
                followSslRedirects(false)
                dns(object : Dns {
                    override fun lookup(hostname: String) = try {
                        urlValidator.resolveAndValidateAddresses(hostname)
                    } catch (e: DomainValidationException) {
                        throw UnknownHostException("SSRF blocked for host '$hostname': ${e.message}")
                    }
                })
            }
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 600_000L
            connectTimeoutMillis = 10_000L
            socketTimeoutMillis = 600_000L
        }
        expectSuccess = false // VortexMQ evaluates 2xx vs 4xx/5xx in RetryPolicyEvaluator
    }

    val httpExecutor = KtorHttpTaskExecutor(httpClient, urlValidator)
    val schedulerEngine = TaskSchedulerEngine(
        queueRepository = queueRepository,
        taskRepository = taskRepository,
        httpTransport = httpExecutor,
        scheduleRepository = scheduleRepository,
        retentionCompletedHours = config.retentionCompletedHours,
        retentionDlqHours = config.retentionDlqHours
    )

    val server = embeddedServer(
        factory = Netty,
        configure = {
            connector {
                port = config.port
                host = config.host
            }
            shutdownGracePeriod = config.drainTimeoutMs
            shutdownTimeout = config.drainTimeoutMs + 5_000L
        }
    ) {
        configureVortexMqModule(
            queueRepository = queueRepository,
            taskRepository = taskRepository,
            schedulerEngine = schedulerEngine,
            config = config,
            urlValidator = urlValidator,
            readinessCheck = { DatabaseFactory.isHealthy(dataSource) && schedulerEngine.isAcceptingClaims() },
            autoStartScheduler = true,
            scheduleRepository = scheduleRepository,
            adminSessionRepository = adminSessionRepository,
            apiKeyRepository = apiKeyRepository
        )

        monitor.subscribe(ApplicationStopped) {
            runBlocking {
                schedulerEngine.stop(drainTimeoutMs = config.drainTimeoutMs)
            }
            httpClient.close()
            dataSource.close()
        }
    }

    server.start(wait = true)
}

fun Application.configureVortexMqModule(
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    config: VortexConfig = VortexConfig.forDevelopment(),
    urlValidator: TargetUrlValidator = TargetUrlValidator(config),
    readinessCheck: () -> Boolean = { true },
    autoStartScheduler: Boolean = true,
    scheduleRepository: ScheduleRepository? = null,
    adminSessionRepository: AdminSessionRepository? = null,
    apiKeyRepository: ApiKeyRepository? = null
) {
    install(CallId) {
        header("X-Request-Id")
        generate { UUID.randomUUID().toString() }
        verify { it.isNotEmpty() && it.length <= 128 }
        replyToHeader("X-Request-Id")
    }

    install(CallLogging) {
        level = Level.INFO
        callIdMdc("call-id")
    }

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
        allowHeader("X-API-Key")
        allowHeader("traceparent")

        when {
            config.corsAllowedOrigins.contains("*") -> anyHost()
            config.corsAllowedOrigins.isNotEmpty() -> {
                config.corsAllowedOrigins.forEach { origin ->
                    runCatching {
                        val uri = URI(origin)
                        val hostWithPort = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
                        allowHost(hostWithPort, schemes = listOf(uri.scheme ?: "https"))
                    }
                }
            }
            config.mode == VortexMode.DEV -> anyHost()
            else -> Unit // Same-origin only in production unless explicitly configured
        }
    }

    install(VortexSecurityHeaders) {
        vortexConfig = config
    }

    install(VortexRequestSizeLimit) {
        maxRequestBytes = config.maxRequestBytes
    }

    install(VortexApiKeyAuth) {
        vortexConfig = config
        this.apiKeyRepository = apiKeyRepository
        this.adminSessionRepository = adminSessionRepository
    }

    install(StatusPages) {
        exception<QueueAlreadyExistsException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiErrorResponse("QUEUE_ALREADY_EXISTS", 409, cause.message ?: "Queue already exists.")
            )
        }
        exception<ScheduleAlreadyExistsException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiErrorResponse("SCHEDULE_ALREADY_EXISTS", 409, cause.message ?: "Schedule already exists.")
            )
        }
        exception<ScheduleNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ApiErrorResponse("SCHEDULE_NOT_FOUND", 404, cause.message ?: "Schedule not found.")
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
                ApiErrorResponse("BAD_REQUEST", 400, cause.message ?: "Invalid request parameters.")
            )
        }
        exception<Throwable> { call, cause ->
            logger.error("Unhandled error processing request:", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiErrorResponse("INTERNAL_ERROR", 500, "Internal server error.")
            )
        }
    }

    routing {
        get("/api/v1/health") {
            call.respond(
                HttpStatusCode.OK,
                mapOf(
                    "service" to "VortexMQ",
                    "version" to VortexConfig.VERSION,
                    "mode" to config.mode.name,
                    "status" to "UP",
                    "timestampMs" to System.currentTimeMillis().toString()
                )
            )
        }

        get("/api/v1/health/live") {
            call.respond(
                HttpStatusCode.OK,
                mapOf("status" to "LIVE", "version" to VortexConfig.VERSION)
            )
        }

        get("/api/v1/health/ready") {
            val ready = readinessCheck()
            val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respond(
                status,
                mapOf(
                    "status" to if (ready) "READY" else "NOT_READY",
                    "version" to VortexConfig.VERSION
                )
            )
        }

        get("/api/v1/auth/status") {
            call.respond(
                HttpStatusCode.OK,
                AuthStatusResponse(
                    authEnabled = config.authEnabled,
                    dashboardLoginEnabled = config.dashboardLoginEnabled,
                    dashboardEnabled = config.dashboardEnabled,
                    demoMode = config.demoMode,
                    mode = config.mode.name,
                    version = VortexConfig.VERSION
                )
            )
        }

        authAndApiKeyRoutes(config, adminSessionRepository, apiKeyRepository)
        queueRoutes(queueRepository, taskRepository, schedulerEngine, urlValidator)
        taskRoutes(queueRepository, taskRepository, schedulerEngine, config, urlValidator)
        scheduleRoutes(scheduleRepository, queueRepository, taskRepository, schedulerEngine, urlValidator)
        if (config.demoMode) {
            mockWorkerRoutes(queueRepository)
        }
        observabilityRoutes(queueRepository, schedulerEngine)
        openApiRoutes()

        // Embedded Web Control Plane at /
        if (config.dashboardEnabled) {
            staticResources("/", "static", index = "index.html")
        }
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
                hmacSecret = "vortex-demo-hmac-payments"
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
                hmacSecret = "vortex-demo-hmac-webhooks"
            ),
            deadLetterConfig = DeadLetterConfig(webhookUrl = defaultWebhook),
            tombstoneTtlMs = 1_800_000L,
            createdAtMs = now + 1,
            updatedAtMs = now + 1
        )
    )
}
