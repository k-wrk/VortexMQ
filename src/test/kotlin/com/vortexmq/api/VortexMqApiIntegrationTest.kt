package com.vortexmq.api

import com.vortexmq.configureVortexMqModule
import com.vortexmq.domain.model.Queue
import com.vortexmq.engine.HttpExecutionResult
import com.vortexmq.engine.TaskHttpTransport
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.infrastructure.persistence.DatabaseFactory
import com.vortexmq.infrastructure.persistence.SqliteQueueRepository
import com.vortexmq.infrastructure.persistence.SqliteTaskRepository
import com.vortexmq.domain.model.Task
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VortexMqApiIntegrationTest {

    @Test
    fun `deve criar fila, agendar task, retornar 409 Conflict em Tombstone duplicada e pausar fila via REST API`() =
        testApplication {
            val tempDbFile = File.createTempFile("vortexmq-api-test-", ".db")
            try {
                val (db, _) = DatabaseFactory.init("jdbc:sqlite:${tempDbFile.absolutePath}")
                val queueRepo = SqliteQueueRepository(db)
                val taskRepo = SqliteTaskRepository(db)
                val noOpTransport = object : TaskHttpTransport {
                    override suspend fun executeTaskRequest(task: Task): HttpExecutionResult =
                        HttpExecutionResult(0, 10, 10, 200, "OK", null, null)

                    override suspend fun notifyDeadLetterWebhook(
                        webhookUrl: String,
                        queue: Queue,
                        task: Task,
                        finalReason: String
                    ) {}
                }
                val scheduler = TaskSchedulerEngine(queueRepo, taskRepo, noOpTransport)

                application {
                    configureVortexMqModule(
                        queueRepository = queueRepo,
                        taskRepository = taskRepo,
                        schedulerEngine = scheduler,
                        autoStartScheduler = false
                    )
                }

                // 1. Health Check
                val healthRes = client.get("/api/v1/health")
                assertEquals(HttpStatusCode.OK, healthRes.status)

                // 2. Cria Fila
                val createQueueRes = client.post("/api/v1/queues") {
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {
                          "name": "emails-queue",
                          "rateLimits": {
                            "maxDispatchesPerSecond": 10.0,
                            "maxBurstSize": 5,
                            "maxConcurrentDispatches": 4
                          },
                          "retryConfig": {
                            "maxAttempts": 3,
                            "minBackoffMs": 1000,
                            "maxBackoffMs": 8000,
                            "maxDoublings": 2
                          }
                        }
                        """.trimIndent()
                    )
                }
                assertEquals(HttpStatusCode.Created, createQueueRes.status)

                // 3. Cria Task com nome determinístico 'welcome-user-42'
                val taskBody = """
                    {
                      "name": "welcome-user-42",
                      "delaySeconds": 30,
                      "httpRequest": {
                        "method": "POST",
                        "url": "http://localhost:8080/api/v1/mock-worker",
                        "body": "{\"userId\": 42}"
                      }
                    }
                """.trimIndent()

                val firstTaskRes = client.post("/api/v1/queues/emails-queue/tasks") {
                    contentType(ContentType.Application.Json)
                    setBody(taskBody)
                }
                assertEquals(HttpStatusCode.Created, firstTaskRes.status)

                // 4. Tenta criar outra task com o mesmo nome -> deve retornar 409 Conflict (Tombstone)
                val duplicateTaskRes = client.post("/api/v1/queues/emails-queue/tasks") {
                    contentType(ContentType.Application.Json)
                    setBody(taskBody)
                }
                assertEquals(HttpStatusCode.Conflict, duplicateTaskRes.status)
                assertTrue(duplicateTaskRes.bodyAsText().contains("TASK_ALREADY_EXISTS_TOMBSTONE"))

                // 5. Pausa a fila via endpoint estilo GCP (:pause)
                val pauseRes = client.post("/api/v1/queues/emails-queue:pause")
                assertEquals(HttpStatusCode.OK, pauseRes.status)
                assertTrue(pauseRes.bodyAsText().contains("\"state\": \"PAUSED\""))
            } finally {
                tempDbFile.delete()
                File("${tempDbFile.absolutePath}-wal").delete()
                File("${tempDbFile.absolutePath}-shm").delete()
            }
        }
}
