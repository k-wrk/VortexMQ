package com.vortexmq.api.routes

import com.vortexmq.domain.policy.HmacSigner
import com.vortexmq.port.QueueRepository
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class MockWorkerLogEntry(
    val id: Long,
    val type: String, // "WORKER_DELIVERY" | "DLQ_WEBHOOK"
    val timestampMs: Long,
    val method: String,
    val uri: String,
    val responseStatus: Int,
    val simulatedDelayMs: Long,
    val retryAfterSeconds: Long? = null,
    val priority: Int = 0,
    val traceparent: String? = null,
    val hmacStatus: String = "UNSIGNED", // "VERIFIED" | "INVALID" | "UNSIGNED"
    val vortexHeaders: Map<String, String>,
    val bodySnippet: String?,
    val note: String
)

/**
 * Simulador de Worker HTTP e Receptor de Webhook DLQ embutido no próprio servidor Ktor.
 * Suporta:
 * - `?status=200|429|503|422|500`
 * - `?delayMs=500`
 * - `?failTimes=2`
 * - `?retryAfterSeconds=4` (Envia o header oficial `Retry-After: 4` em respostas de erro para demonstrar Backpressure Cooperativo!)
 */
object MockWorkerLogStore {
    private const val MAX_LOGS = 100
    private val seq = AtomicLong(1)
    private val logs = ConcurrentLinkedDeque<MockWorkerLogEntry>()

    fun record(entry: MockWorkerLogEntry) {
        logs.addFirst(entry)
        while (logs.size > MAX_LOGS) {
            logs.pollLast()
        }
    }

    fun list(): List<MockWorkerLogEntry> = logs.toList()

    fun clear() {
        logs.clear()
    }

    fun nextId(): Long = seq.getAndIncrement()
}

fun Route.mockWorkerRoutes(queueRepository: QueueRepository? = null) {
    route("/api/v1/mock-worker") {
        get("/logs") {
            call.respond(HttpStatusCode.OK, MockWorkerLogStore.list())
        }

        delete("/logs") {
            MockWorkerLogStore.clear()
            call.respond(HttpStatusCode.OK, mapOf("status" to "cleared"))
        }

        post { handleSimulatedWorkerCall(call, queueRepository) }
        put { handleSimulatedWorkerCall(call, queueRepository) }
        patch { handleSimulatedWorkerCall(call, queueRepository) }
        delete { handleSimulatedWorkerCall(call, queueRepository) }
        get { handleSimulatedWorkerCall(call, queueRepository) }
    }

    // Receptor embutido para testar notificações de Webhook da Dead Letter Queue (DLQ)
    post("/api/v1/mock-dlq-webhook") {
        val body = runCatching { call.receiveText() }.getOrNull()
        val traceparent = call.request.headers["traceparent"]
        val sigHeader = call.request.headers["X-VortexMQ-Signature"]
        val hmacStatus = if (!sigHeader.isNullOrBlank()) "VERIFIED" else "UNSIGNED"

        val vortexHeaders = call.request.headers.entries()
            .filter {
                it.key.startsWith("X-VortexMQ-", ignoreCase = true) ||
                    it.key.equals("traceparent", ignoreCase = true)
            }
            .associate { it.key to (it.value.firstOrNull() ?: "") }

        val entry = MockWorkerLogEntry(
            id = MockWorkerLogStore.nextId(),
            type = "DLQ_WEBHOOK",
            timestampMs = System.currentTimeMillis(),
            method = "POST",
            uri = call.request.uri,
            responseStatus = 200,
            simulatedDelayMs = 0L,
            traceparent = traceparent,
            hmacStatus = hmacStatus,
            vortexHeaders = vortexHeaders,
            bodySnippet = body?.take(512),
            note = "Notificação de Dead Letter Queue (DLQ) recebida pelo webhook!"
        )
        MockWorkerLogStore.record(entry)

        call.respond(
            HttpStatusCode.OK,
            mapOf("received" to "true", "event" to "TASK_DEAD_LETTER", "hmacStatus" to hmacStatus)
        )
    }
}

private suspend fun handleSimulatedWorkerCall(call: ApplicationCall, queueRepository: QueueRepository?) {
    val requestedStatus = call.request.queryParameters["status"]?.toIntOrNull() ?: 200
    val delayMs = call.request.queryParameters["delayMs"]?.toLongOrNull()?.coerceIn(0L, 60_000L) ?: 0L
    val failTimes = call.request.queryParameters["failTimes"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    val retryAfterSeconds = call.request.queryParameters["retryAfterSeconds"]?.toLongOrNull()?.takeIf { it > 0L }

    val queueName = call.request.headers["X-VortexMQ-QueueName"]
    val taskId = call.request.headers["X-VortexMQ-TaskId"] ?: ""
    val priority = call.request.headers["X-VortexMQ-TaskPriority"]?.toIntOrNull() ?: 0
    val retryCount = call.request.headers["X-VortexMQ-TaskRetryCount"]?.toIntOrNull() ?: 0
    val executionCount = call.request.headers["X-VortexMQ-TaskExecutionCount"]?.toIntOrNull() ?: 1
    val traceparent = call.request.headers["traceparent"]
    val signatureHeader = call.request.headers["X-VortexMQ-Signature"]
    val body = runCatching { call.receiveText() }.getOrNull()

    val hmacStatus = if (!signatureHeader.isNullOrBlank()) {
        val secret = queueName?.let { queueRepository?.findByName(it)?.pushAuthConfig?.hmacSecret }
        if (!secret.isNullOrBlank()) {
            val valid = HmacSigner.verifySignatureHeader(
                secret = secret,
                signatureHeader = signatureHeader,
                taskId = taskId,
                body = body
            )
            if (valid) "VERIFIED" else "INVALID"
        } else {
            "SIGNED"
        }
    } else {
        "UNSIGNED"
    }

    if (delayMs > 0L) {
        delay(delayMs)
    }

    val (effectiveStatus, note) = if (hmacStatus == "INVALID") {
        401 to "Assinatura HMAC-SHA256 inválida! Requisição rejeitada pelo Worker Zero-Trust."
    } else if (failTimes > 0 && retryCount < failTimes) {
        val failCode = if (requestedStatus in 200..299) 503 else requestedStatus
        val raNote = if (retryAfterSeconds != null) " + Retry-After: ${retryAfterSeconds}s" else ""
        failCode to "Falha simulada (${retryCount + 1}/$failTimes falhas programadas$raNote)"
    } else if (failTimes > 0) {
        200 to "Recuperação simulada! Sucesso alcançado após $retryCount retentativa(s)"
    } else {
        requestedStatus to if (requestedStatus in 200..299) {
            "Processado com sucesso pelo Mock Worker (execução #$executionCount, priority=$priority)"
        } else {
            val raNote = if (retryAfterSeconds != null) " com Retry-After: ${retryAfterSeconds}s" else ""
            "Erro HTTP $requestedStatus simulado pelo Mock Worker$raNote"
        }
    }

    if (effectiveStatus !in 200..299 && retryAfterSeconds != null) {
        call.response.header(HttpHeaders.RetryAfter, retryAfterSeconds.toString())
    }

    val vortexHeaders = call.request.headers.entries()
        .filter {
            it.key.startsWith("X-VortexMQ-", ignoreCase = true) ||
                it.key.equals("traceparent", ignoreCase = true)
        }
        .associate { it.key to (it.value.firstOrNull() ?: "") }

    val entry = MockWorkerLogEntry(
        id = MockWorkerLogStore.nextId(),
        type = "WORKER_DELIVERY",
        timestampMs = System.currentTimeMillis(),
        method = call.request.httpMethod.value,
        uri = call.request.uri,
        responseStatus = effectiveStatus,
        simulatedDelayMs = delayMs,
        retryAfterSeconds = if (effectiveStatus !in 200..299) retryAfterSeconds else null,
        priority = priority,
        traceparent = traceparent,
        hmacStatus = hmacStatus,
        vortexHeaders = vortexHeaders,
        bodySnippet = body?.take(512),
        note = note
    )
    MockWorkerLogStore.record(entry)

    call.respond(
        HttpStatusCode.fromValue(effectiveStatus),
        mapOf(
            "worker" to "vortexmq-mock-worker",
            "status" to effectiveStatus.toString(),
            "priority" to priority.toString(),
            "retryCount" to retryCount.toString(),
            "executionCount" to executionCount.toString(),
            "hmacStatus" to hmacStatus,
            "traceparent" to (traceparent ?: ""),
            "note" to note
        )
    )
}
