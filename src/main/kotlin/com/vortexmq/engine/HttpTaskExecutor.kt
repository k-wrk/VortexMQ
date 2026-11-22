package com.vortexmq.engine

import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAttempt
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Resultado bruto do transporte HTTP após tentar entregar uma Task ao worker de destino.
 */
data class HttpExecutionResult(
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val durationMs: Long,
    val statusCode: Int?,
    val responseSnippet: String?,
    val errorType: String?,
    val errorMessage: String?
)

/**
 * Payload enviado ao Webhook de Dead Letter Queue (DLQ) quando uma task esgota todas as tentativas.
 */
@Serializable
data class DeadLetterWebhookPayload(
    val event: String = "TASK_DEAD_LETTER",
    val queueName: String,
    val taskId: String,
    val taskName: String,
    val targetUrl: String,
    val httpMethod: String,
    val originalBody: String?,
    val attemptCount: Int,
    val totalExecutionCount: Int,
    val lastStatusCode: Int?,
    val lastErrorMessage: String,
    val timestampMs: Long
)

/**
 * Abstração do executor HTTP Push (permite injeção de mocks determinísticos em testes unitários do motor).
 */
interface TaskHttpTransport {
    suspend fun executeTaskRequest(task: Task): HttpExecutionResult
    suspend fun notifyDeadLetterWebhook(webhookUrl: String, queue: Queue, task: Task, finalReason: String)
}

/**
 * Implementação real baseada no Ktor `HttpClient`.
 * Injeta os headers padronizados `X-VortexMQ-*` (equivalentes aos `X-CloudTasks-*` do GCP)
 * para permitir rastreabilidade e idempotência no worker de destino.
 */
class KtorHttpTaskExecutor(
    private val httpClient: HttpClient
) : TaskHttpTransport {

    private val logger = LoggerFactory.getLogger(KtorHttpTaskExecutor::class.java)
    private val json = Json { prettyPrint = false }

    override suspend fun executeTaskRequest(task: Task): HttpExecutionResult {
        val startedAt = System.currentTimeMillis()
        val retryCount = (task.attemptCount - 1).coerceAtLeast(0)

        return try {
            withTimeout(task.dispatchDeadlineMs) {
                val response = httpClient.request(task.httpRequest.url) {
                    method = when (task.httpRequest.method) {
                        HttpMethodType.POST -> HttpMethod.Post
                        HttpMethodType.PUT -> HttpMethod.Put
                        HttpMethodType.PATCH -> HttpMethod.Patch
                        HttpMethodType.DELETE -> HttpMethod.Delete
                        HttpMethodType.GET -> HttpMethod.Get
                    }

                    // 1. Headers customizados definidos pelo produtor da task
                    task.httpRequest.headers.forEach { (k, v) ->
                        header(k, v)
                    }

                    // 2. Headers de metadados injetados pelo orquestrador (estilo GCP Cloud Tasks)
                    header("X-VortexMQ-QueueName", task.queueName)
                    header("X-VortexMQ-TaskName", task.taskName)
                    header("X-VortexMQ-TaskId", task.id)
                    header("X-VortexMQ-TaskRetryCount", retryCount.toString())
                    header("X-VortexMQ-TaskExecutionCount", task.totalExecutionCount.toString())
                    header("X-VortexMQ-TaskETA", task.scheduleTimeMs.toString())

                    if (!task.httpRequest.body.isNullOrEmpty()) {
                        if (!task.httpRequest.headers.keys.any { it.equals(HttpHeaders.ContentType, ignoreCase = true) }) {
                            contentType(ContentType.Application.Json)
                        }
                        setBody(task.httpRequest.body)
                    }
                }

                val finishedAt = System.currentTimeMillis()
                val rawBody = runCatching { response.bodyAsText() }.getOrDefault("")
                val snippet = rawBody.take(1024).ifBlank { null }
                val code = response.status.value
                val isSuccess = code in 200..299

                HttpExecutionResult(
                    startedAtMs = startedAt,
                    finishedAtMs = finishedAt,
                    durationMs = (finishedAt - startedAt).coerceAtLeast(0L),
                    statusCode = code,
                    responseSnippet = snippet,
                    errorType = if (isSuccess) null else "HTTP_${code}",
                    errorMessage = if (isSuccess) null else "Worker retornou HTTP $code${snippet?.let { ": $it" } ?: ""}"
                )
            }
        } catch (e: TimeoutCancellationException) {
            val finishedAt = System.currentTimeMillis()
            HttpExecutionResult(
                startedAtMs = startedAt,
                finishedAtMs = finishedAt,
                durationMs = (finishedAt - startedAt).coerceAtLeast(0L),
                statusCode = null,
                responseSnippet = null,
                errorType = "DISPATCH_DEADLINE_EXCEEDED",
                errorMessage = "Timeout após ${task.dispatchDeadlineMs}ms aguardando resposta de ${task.httpRequest.url}"
            )
        } catch (e: HttpRequestTimeoutException) {
            val finishedAt = System.currentTimeMillis()
            HttpExecutionResult(
                startedAtMs = startedAt,
                finishedAtMs = finishedAt,
                durationMs = (finishedAt - startedAt).coerceAtLeast(0L),
                statusCode = null,
                responseSnippet = null,
                errorType = "HTTP_TIMEOUT",
                errorMessage = "Timeout de socket/requisição HTTP: ${e.message}"
            )
        } catch (e: Exception) {
            val finishedAt = System.currentTimeMillis()
            HttpExecutionResult(
                startedAtMs = startedAt,
                finishedAtMs = finishedAt,
                durationMs = (finishedAt - startedAt).coerceAtLeast(0L),
                statusCode = null,
                responseSnippet = null,
                errorType = "CONNECTION_ERROR",
                errorMessage = "${e::class.simpleName}: ${e.message ?: "Falha de conexão com o worker"}"
            )
        }
    }

    override suspend fun notifyDeadLetterWebhook(
        webhookUrl: String,
        queue: Queue,
        task: Task,
        finalReason: String
    ) {
        try {
            val payload = DeadLetterWebhookPayload(
                queueName = queue.name,
                taskId = task.id,
                taskName = task.taskName,
                targetUrl = task.httpRequest.url,
                httpMethod = task.httpRequest.method.name,
                originalBody = task.httpRequest.body,
                attemptCount = task.attemptCount,
                totalExecutionCount = task.totalExecutionCount,
                lastStatusCode = task.lastStatusCode,
                lastErrorMessage = finalReason,
                timestampMs = System.currentTimeMillis()
            )
            withTimeout(10_000L) {
                httpClient.request(webhookUrl) {
                    method = HttpMethod.Post
                    contentType(ContentType.Application.Json)
                    header("X-VortexMQ-Event", "TASK_DEAD_LETTER")
                    header("X-VortexMQ-QueueName", queue.name)
                    header("X-VortexMQ-TaskName", task.taskName)
                    setBody(json.encodeToString(payload))
                }
            }
        } catch (e: Exception) {
            logger.warn("Falha ao notificar DLQ Webhook '{}' para a task '{}': {}", webhookUrl, task.id, e.message)
        }
    }
}
