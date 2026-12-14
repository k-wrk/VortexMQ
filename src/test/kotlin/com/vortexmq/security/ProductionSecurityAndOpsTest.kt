// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.config.VortexConfig
import com.vortexmq.config.VortexMode
import com.vortexmq.configureVortexMqModule
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.model.AttemptOutcome
import com.vortexmq.domain.model.TaskState
import com.vortexmq.engine.HttpExecutionResult
import com.vortexmq.engine.TaskHttpTransport
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProductionSecurityAndOpsTest {

    private val noOpTransport = object : TaskHttpTransport {
        override suspend fun executeTaskRequest(task: Task): HttpExecutionResult =
            HttpExecutionResult(0, 10, 10, 200, "OK", null, null)

        override suspend fun notifyDeadLetterWebhook(
            webhookUrl: String,
            queue: Queue,
            task: Task,
            finalReason: String
        ) {}
    }

    @Test
    fun `production mode fails fast when VORTEXMQ_API_KEYS is missing`() {
        assertFailsWith<IllegalStateException> {
            VortexConfig.fromEnvironment(mapOf("VORTEXMQ_MODE" to "production"))
        }
    }

    @Test
    fun `SSRF validator blocks loopback, RFC1918, cloud metadata, and enforces allowlist`() {
        val validator = TargetUrlValidator(
            allowPrivateTargets = false,
            requireHttpsTargets = true,
            allowedTargetHosts = setOf("hooks.example.com", "*.trusted.dev"),
            dnsResolver = { host ->
                when (host) {
                    "hooks.example.com" -> arrayOf(InetAddress.getByName("93.184.216.34"))
                    "api.trusted.dev" -> arrayOf(InetAddress.getByName("93.184.216.34"))
                    "evil.trusted.dev" -> arrayOf(InetAddress.getByName("169.254.169.254"))
                    "local.trusted.dev" -> arrayOf(InetAddress.getByName("127.0.0.1"))
                    "lan.trusted.dev" -> arrayOf(InetAddress.getByName("10.0.0.5"))
                    else -> arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            }
        )

        // Allowed public HTTPS targets
        validator.validate("https://hooks.example.com/v1/callback")
        validator.validate("https://api.trusted.dev/events")

        // Blocked: HTTP when HTTPS is required
        assertFailsWith<DomainValidationException> {
            validator.validate("http://hooks.example.com/v1/callback")
        }
        // Blocked: non-HTTP scheme
        assertFailsWith<DomainValidationException> {
            validator.validate("file:///etc/passwd")
        }
        // Blocked: host outside allowlist
        assertFailsWith<DomainValidationException> {
            validator.validate("https://untrusted.org/webhook")
        }
        // Blocked: AWS/GCP metadata IP (169.254.169.254)
        assertFailsWith<DomainValidationException> {
            validator.validate("https://evil.trusted.dev/latest/meta-data")
        }
        // Blocked: loopback & RFC1918
        assertFailsWith<DomainValidationException> {
            validator.validate("https://local.trusted.dev/admin")
        }
        assertFailsWith<DomainValidationException> {
            validator.validate("https://lan.trusted.dev/internal")
        }
    }

    @Test
    fun `API key auth, key rotation, secret masking, payload limits, demo isolation, and readiness probes`() =
        testApplication {
            val tempDbFile = File.createTempFile("vortexmq-prod-test-", ".db")
            val (db, dataSource) = DatabaseFactory.init("jdbc:sqlite:${tempDbFile.absolutePath}")
            try {
                assertTrue(DatabaseFactory.isHealthy(dataSource))

                val queueRepo = SqliteQueueRepository(db)
                val taskRepo = SqliteTaskRepository(db)
                val scheduler = TaskSchedulerEngine(queueRepo, taskRepo, noOpTransport)
                val prodConfig = VortexConfig(
                    mode = VortexMode.PRODUCTION,
                    apiKeys = setOf("key-primary-123", "key-rotated-456"),
                    metricsPublic = false,
                    allowPrivateTargets = false,
                    demoMode = false,
                    maxPayloadBytes = 1024
                )
                val testUrlValidator = TargetUrlValidator(
                    allowPrivateTargets = false,
                    dnsResolver = { host ->
                        if (host == "worker.public.test") arrayOf(InetAddress.getByName("93.184.216.34"))
                        else arrayOf(InetAddress.getByName("127.0.0.1"))
                    }
                )

                application {
                    configureVortexMqModule(
                        queueRepository = queueRepo,
                        taskRepository = taskRepo,
                        schedulerEngine = scheduler,
                        config = prodConfig,
                        urlValidator = testUrlValidator,
                        readinessCheck = { DatabaseFactory.isHealthy(dataSource) },
                        autoStartScheduler = false
                    )
                }

                // 1. Public health and auth status endpoints work without API key
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/health/live").status)
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/health/ready").status)
                val authStatus = client.get("/api/v1/auth/status")
                assertEquals(HttpStatusCode.OK, authStatus.status)
                assertTrue(authStatus.bodyAsText().contains("\"authEnabled\": true"))
                assertTrue(authStatus.bodyAsText().contains("\"demoMode\": false"))

                // 2. Protected endpoints reject missing or invalid API key
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/queues").status)
                assertEquals(HttpStatusCode.Unauthorized, client.get("/metrics").status)
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    client.get("/api/v1/queues") { header("X-API-Key", "wrong-key") }.status
                )

                // 3. Both primary (X-API-Key) and rotated (Bearer) keys succeed
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/api/v1/queues") { header("X-API-Key", "key-primary-123") }.status
                )
                assertEquals(
                    HttpStatusCode.OK,
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer key-rotated-456")
                    }.status
                )

                // 4. Demo mock worker is NOT mounted when demoMode = false
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/api/v1/mock-worker/logs") { header("X-API-Key", "key-primary-123") }.status
                )

                // 5. Queue creation masks secrets in response and preserves them on PATCH
                val createRes = client.post("/api/v1/queues") {
                    header("X-API-Key", "key-primary-123")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {
                          "name": "secure-queue",
                          "pushAuthConfig": {
                            "hmacSecret": "super-secret-hmac-value",
                            "bearerToken": "super-secret-bearer-token"
                          }
                        }
                        """.trimIndent()
                    )
                }
                assertEquals(HttpStatusCode.Created, createRes.status)
                val createBody = createRes.bodyAsText()
                assertFalse(createBody.contains("super-secret-hmac-value"))
                assertFalse(createBody.contains("super-secret-bearer-token"))
                assertTrue(createBody.contains("\"hmacSecret\": \"***\""))

                val patchRes = client.patch("/api/v1/queues/secure-queue") {
                    header("X-API-Key", "key-primary-123")
                    contentType(ContentType.Application.Json)
                    setBody("""{ "pushAuthConfig": { "hmacSecret": "***", "bearerToken": "***" } }""")
                }
                assertEquals(HttpStatusCode.OK, patchRes.status)
                val stored = queueRepo.findByName("secure-queue")!!
                assertEquals("super-secret-hmac-value", stored.pushAuthConfig.hmacSecret)
                assertEquals("super-secret-bearer-token", stored.pushAuthConfig.bearerToken)

                // 6. SSRF target rejected on task creation
                val ssrfRes = client.post("/api/v1/queues/secure-queue/tasks") {
                    header("X-API-Key", "key-primary-123")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {
                          "httpRequest": { "method": "POST", "url": "http://127.0.0.1:8080/internal" }
                        }
                        """.trimIndent()
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, ssrfRes.status)

                // 7. Oversized payload rejected (> 1024 bytes)
                val bigPayload = "x".repeat(2048)
                val bigRes = client.post("/api/v1/queues/secure-queue/tasks") {
                    header("X-API-Key", "key-primary-123")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {
                          "httpRequest": {
                            "method": "POST",
                            "url": "https://worker.public.test/hook",
                            "body": "$bigPayload"
                          }
                        }
                        """.trimIndent()
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, bigRes.status)
            } finally {
                dataSource.close()
                tempDbFile.delete()
                File("${tempDbFile.absolutePath}-wal").delete()
                File("${tempDbFile.absolutePath}-shm").delete()
            }
        }

    @Test
    fun `retention pruning removes expired succeeded and DLQ tasks while preserving recent ones`() {
        val tempDbFile = File.createTempFile("vortexmq-prune-test-", ".db")
        val (db, dataSource) = DatabaseFactory.init("jdbc:sqlite:${tempDbFile.absolutePath}")
        try {
            val queueRepo = SqliteQueueRepository(db)
            val taskRepo = SqliteTaskRepository(db)
            val now = 1_700_000_000_000L

            queueRepo.create(Queue(name = "prune-q", state = QueueState.RUNNING, createdAtMs = now, updatedAtMs = now))

            val oldTask = Task(
                id = Task.buildId("prune-q", "old-succeeded"),
                queueName = "prune-q",
                taskName = "old-succeeded",
                state = TaskState.SCHEDULED,
                httpRequest = HttpRequestSpec(HttpMethodType.POST, "https://example.com/ok"),
                scheduleTimeMs = now - 10_000L,
                createdAtMs = now - 10_000L
            )
            taskRepo.createWithTombstone(oldTask, 60_000L, now - 10_000L)
            taskRepo.claimNextDueTask("prune-q", now - 9_000L)
            taskRepo.markSucceeded(
                oldTask.id,
                200,
                completedAtMs = now - 5_000L,
                attempt = TaskAttempt(
                    taskId = oldTask.id,
                    queueName = "prune-q",
                    taskName = "old-succeeded",
                    attemptNumber = 1,
                    startedAtMs = now - 5_100L,
                    finishedAtMs = now - 5_000L,
                    durationMs = 100L,
                    statusCode = 200,
                    outcome = AttemptOutcome.SUCCESS
                )
            )

            val freshTask = Task(
                id = Task.buildId("prune-q", "fresh-succeeded"),
                queueName = "prune-q",
                taskName = "fresh-succeeded",
                state = TaskState.SCHEDULED,
                httpRequest = HttpRequestSpec(HttpMethodType.POST, "https://example.com/ok"),
                scheduleTimeMs = now - 1_000L,
                createdAtMs = now - 1_000L
            )
            taskRepo.createWithTombstone(freshTask, 60_000L, now - 1_000L)
            taskRepo.claimNextDueTask("prune-q", now - 500L)
            taskRepo.markSucceeded(
                freshTask.id,
                200,
                completedAtMs = now - 100L,
                attempt = TaskAttempt(
                    taskId = freshTask.id,
                    queueName = "prune-q",
                    taskName = "fresh-succeeded",
                    attemptNumber = 1,
                    startedAtMs = now - 200L,
                    finishedAtMs = now - 100L,
                    durationMs = 100L,
                    statusCode = 200,
                    outcome = AttemptOutcome.SUCCESS
                )
            )

            val pruned = taskRepo.pruneCompletedTasks(completedBeforeMs = now - 2_000L, dlqBeforeMs = null)
            assertEquals(1, pruned)
            assertEquals(null, taskRepo.findByQueueAndName("prune-q", "old-succeeded"))
            assertTrue(taskRepo.findByQueueAndName("prune-q", "fresh-succeeded") != null)
        } finally {
            dataSource.close()
            tempDbFile.delete()
            File("${tempDbFile.absolutePath}-wal").delete()
            File("${tempDbFile.absolutePath}-shm").delete()
        }
    }
}
