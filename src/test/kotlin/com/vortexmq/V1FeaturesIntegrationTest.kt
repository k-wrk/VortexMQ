// SPDX-License-Identifier: Apache-2.0
package com.vortexmq

import com.vortexmq.config.VortexConfig
import com.vortexmq.config.VortexMode
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.Task
import com.vortexmq.engine.HttpExecutionResult
import com.vortexmq.engine.TaskHttpTransport
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteScheduleRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import com.vortexmq.security.SqliteAdminSessionRepository
import com.vortexmq.security.SqliteApiKeyRepository
import io.ktor.client.request.delete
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class V1FeaturesIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val noopTransport = object : TaskHttpTransport {
        override suspend fun executeTaskRequest(task: Task): HttpExecutionResult =
            HttpExecutionResult(
                startedAtMs = System.currentTimeMillis(),
                finishedAtMs = System.currentTimeMillis() + 5L,
                durationMs = 5L,
                statusCode = 200,
                responseSnippet = "ok",
                errorType = null,
                errorMessage = null
            )

        override suspend fun notifyDeadLetterWebhook(
            webhookUrl: String,
            queue: Queue,
            task: Task,
            finalReason: String
        ) = Unit
    }

    @Test
    fun `superadmin login, managed API keys lifecycle, schedules, and OpenAPI work end-to-end`() = testApplication {
        val dbFile = File.createTempFile("vortexmq-v1-${UUID.randomUUID()}", ".db")
        dbFile.deleteOnExit()
        val (database, dataSource) = DatabaseFactory.init("jdbc:sqlite:${dbFile.absolutePath}")

        val config = VortexConfig(
            mode = VortexMode.PRODUCTION,
            dbUrl = "jdbc:sqlite:${dbFile.absolutePath}",
            superadminEmail = "admin@vortexmq.local",
            superadminPassword = "super-secret-password",
            allowPrivateTargets = true,
            demoMode = false
        ).also { it.validate() }

        val queueRepo = SqliteQueueRepository(database)
        val taskRepo = SqliteTaskRepository(database)
        val scheduleRepo = SqliteScheduleRepository(database)
        val sessionRepo = SqliteAdminSessionRepository(database)
        val apiKeyRepo = SqliteApiKeyRepository(database)
        val engine = TaskSchedulerEngine(
            queueRepository = queueRepo,
            taskRepository = taskRepo,
            httpTransport = noopTransport,
            scheduleRepository = scheduleRepo
        )

        application {
            configureVortexMqModule(
                queueRepository = queueRepo,
                taskRepository = taskRepo,
                schedulerEngine = engine,
                config = config,
                autoStartScheduler = false,
                scheduleRepository = scheduleRepo,
                adminSessionRepository = sessionRepo,
                apiKeyRepository = apiKeyRepo
            )
        }

        try {
            // 1. OpenAPI & Swagger UI are publicly accessible + security headers present
            val openapiRes = client.get("/openapi.json")
            assertEquals(HttpStatusCode.OK, openapiRes.status)
            assertTrue(openapiRes.bodyAsText().contains("\"version\": \"1.0.1\""))
            assertEquals("nosniff", openapiRes.headers["X-Content-Type-Options"])
            assertEquals("DENY", openapiRes.headers["X-Frame-Options"])
            assertNotNull(openapiRes.headers["Content-Security-Policy"])

            val docsRes = client.get("/docs")
            assertEquals(HttpStatusCode.OK, docsRes.status)
            assertTrue(docsRes.bodyAsText().contains("SwaggerUIBundle"))

            // 2. Unauthenticated API calls are rejected with 401
            val unauthQueues = client.get("/api/v1/queues")
            assertEquals(HttpStatusCode.Unauthorized, unauthQueues.status)

            // 3. Superadmin login issues HttpOnly session cookie
            val loginRes = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"admin@vortexmq.local","password":"super-secret-password"}""")
            }
            assertEquals(HttpStatusCode.OK, loginRes.status)
            val setCookieHeader = loginRes.headers[HttpHeaders.SetCookie]
            assertNotNull(setCookieHeader)
            val sessionCookie = setCookieHeader.substringBefore(";")
            assertTrue(sessionCookie.startsWith("vortexmq_session="))

            // 4. Create a scoped managed API key (default service scopes, NOT admin) using the session cookie
            val createKeyRes = client.post("/api/v1/api-keys") {
                header(HttpHeaders.Cookie, sessionCookie)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"backend-worker"}""")
            }
            assertEquals(HttpStatusCode.Created, createKeyRes.status)
            val createdKeyObj = json.parseToJsonElement(createKeyRes.bodyAsText()).jsonObject
            val secretKey = createdKeyObj["secretKey"]!!.jsonPrimitive.content
            val keyId = createdKeyObj["apiKey"]!!.jsonObject["id"]!!.jsonPrimitive.content
            assertTrue(secretKey.startsWith("vmq_live_"))

            // 4.5 Service API key MUST be forbidden (403) from managing API keys or creating queues
            val forbiddenKeys = client.get("/api/v1/api-keys") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
            }
            assertEquals(HttpStatusCode.Forbidden, forbiddenKeys.status)

            val forbiddenQueueCreate = client.post("/api/v1/queues") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"unauthorized-queue"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, forbiddenQueueCreate.status)

            // 5. Superadmin creates the queue; service API key creates and triggers a Cron schedule on it
            val createQueueRes = client.post("/api/v1/queues") {
                header(HttpHeaders.Cookie, sessionCookie)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"billing-cron"}""")
            }
            assertEquals(HttpStatusCode.Created, createQueueRes.status)

            // 5.5 Reserved headers (Host / X-VortexMQ-*) are rejected with 400
            val badHeaderTask = client.post("/api/v1/queues/billing-cron/tasks") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "httpRequest": {
                        "method": "POST",
                        "url": "http://localhost:9999/sync",
                        "headers": { "X-VortexMQ-Signature": "forged" }
                      }
                    }
                    """.trimIndent()
                )
            }
            assertEquals(HttpStatusCode.BadRequest, badHeaderTask.status)

            val createSchedRes = client.post("/api/v1/schedules") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "name": "nightly-sync",
                      "queueName": "billing-cron",
                      "cronExpression": "0 3 * * *",
                      "timezone": "UTC",
                      "httpRequest": {
                        "method": "POST",
                        "url": "http://localhost:9999/sync",
                        "body": "{\"job\":\"sync\"}"
                      }
                    }
                    """.trimIndent()
                )
            }
            assertEquals(HttpStatusCode.Created, createSchedRes.status)

            // 6. Trigger schedule manually -> creates a task in billing-cron
            val triggerRes = client.post("/api/v1/schedules/nightly-sync:trigger") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
            }
            assertEquals(HttpStatusCode.Created, triggerRes.status)

            val tasksRes = client.get("/api/v1/queues/billing-cron/tasks") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
            }
            assertEquals(HttpStatusCode.OK, tasksRes.status)
            assertEquals(1, json.parseToJsonElement(tasksRes.bodyAsText()).jsonArray.size)

            // 7. Pause and delete schedule
            val pauseRes = client.patch("/api/v1/schedules/nightly-sync") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
                contentType(ContentType.Application.Json)
                setBody("""{"state":"PAUSED"}""")
            }
            assertEquals(HttpStatusCode.OK, pauseRes.status)
            assertEquals("PAUSED", json.parseToJsonElement(pauseRes.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)

            val delSchedRes = client.delete("/api/v1/schedules/nightly-sync") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
            }
            assertEquals(HttpStatusCode.OK, delSchedRes.status)

            // 8. Revoke API key -> subsequent requests with it must fail with 401
            val revokeRes = client.delete("/api/v1/api-keys/$keyId") {
                header(HttpHeaders.Cookie, sessionCookie)
            }
            assertEquals(HttpStatusCode.OK, revokeRes.status)

            val revokedAccess = client.get("/api/v1/queues") {
                header(HttpHeaders.Authorization, "Bearer $secretKey")
            }
            assertEquals(HttpStatusCode.Unauthorized, revokedAccess.status)

            // 9. Login rate limiter blocks brute-force attempts with 429
            repeat(5) {
                val badLogin = client.post("/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"admin@vortexmq.local","password":"wrong-password"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, badLogin.status)
            }
            val rateLimitedLogin = client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"admin@vortexmq.local","password":"wrong-password"}""")
            }
            assertEquals(HttpStatusCode.TooManyRequests, rateLimitedLogin.status)
            assertNotNull(rateLimitedLogin.headers[HttpHeaders.RetryAfter])
        } finally {
            dataSource.close()
        }
    }

    @Test
    fun `SecretCipher encrypts and decrypts queue secrets with AES-256-GCM`() {
        val cipher = com.vortexmq.security.SecretCipher("my-32-byte-production-master-key")
        assertTrue(cipher.enabled)
        val encrypted = cipher.encrypt("whsec_super_secret_hmac")
        assertNotNull(encrypted)
        assertTrue(encrypted.startsWith("enc:v1:"))
        assertTrue(!encrypted.contains("whsec_super_secret_hmac"))
        assertEquals("whsec_super_secret_hmac", cipher.decrypt(encrypted))
    }

    @Test
    fun `production config rejects weak or placeholder superadmin passwords`() {
        kotlin.test.assertFailsWith<IllegalStateException> {
            VortexConfig(
                mode = VortexMode.PRODUCTION,
                superadminEmail = "admin@vortexmq.local",
                superadminPassword = "change-me-strong-password"
            ).validate()
        }
        kotlin.test.assertFailsWith<IllegalStateException> {
            VortexConfig(
                mode = VortexMode.PRODUCTION,
                superadminEmail = "admin@vortexmq.local",
                superadminPassword = "short"
            ).validate()
        }
    }
}
