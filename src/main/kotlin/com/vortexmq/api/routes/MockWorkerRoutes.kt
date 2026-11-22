package com.vortexmq.api.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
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
    val vortexHeaders: Map<String, String>,
    val bodySnippet: String?,
    val note: String
)

/**
 * Simulador de Worker HTTP e Receptor de Webhook DLQ embutido no próprio servidor Ktor.
 *
 * Permite experimentar na prática os conceitos arquiteturais do VortexMQ sem precisar subir outro microsserviço:
 * - `?status=200` (ou `503`, `429`, `400`, `500`) -> Define o HTTP status code retornado.
 * - `?delayMs=500` -> Simula latência do worker ($W$ na Lei de Little) para observar `maxConcurrentDispatches` atuando.
 * - `?failTimes=2` -> Lê o header `X-VortexMQ-TaskRetryCount`: falha com HTTP 503 nas primeiras `N` tentativas
 *   e retorna HTTP 200 automaticamente na tentativa `N + 1`! Ideal para ver o Exponential Backoff funcionando.
 */
object MockWorkerLogStore {
    private const val MAX_LOGS = 80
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

fun Route.mockWorkerRoutes() {
    route("/api/v1/mock-worker") {
        get("/logs") {
            call.respond(HttpStatusCode.OK, MockWorkerLogStore.list())
        }

        delete("/logs") {
            MockWorkerLogStore.clear()
            call.respond(HttpStatusCode.OK, mapOf("status" to "cleared"))
        }

        post { handleSimulatedWorkerCall(call) }
        put { handleSimulatedWorkerCall(call) }
        patch { handleSimulatedWorkerCall(call) }
        delete { handleSimulatedWorkerCall(call) }
        get { handleSimulatedWorkerCall(call) }
    }

    // Receptor embutido para testar notificações de Webhook da Dead Letter Queue (DLQ)
    post("/api/v1/mock-dlq-webhook") {
        val body = runCatching { call.receiveText() }.getOrNull()
        val vortexHeaders = call.request.headers.entries()
            .filter { it.key.startsWith("X-VortexMQ-", ignoreCase = true) }
            .associate { it.key to (it.value.firstOrNull() ?: "") }

        val entry = MockWorkerLogEntry(
            id = MockWorkerLogStore.nextId(),
            type = "DLQ_WEBHOOK",
            timestampMs = System.currentTimeMillis(),
            method = "POST",
            uri = call.request.uri,
            responseStatus = 200,
            simulatedDelayMs = 0L,
            vortexHeaders = vortexHeaders,
            bodySnippet = body?.take(512),
            note = "Notificação de Dead Letter Queue (DLQ) recebida pelo webhook!"
        )
        MockWorkerLogStore.record(entry)

        call.respond(
            HttpStatusCode.OK,
            mapOf("received" to "true", "event" to "TASK_DEAD_LETTER")
        )
    }
}

private suspend fun handleSimulatedWorkerCall(call: ApplicationCall) {
    val requestedStatus = call.request.queryParameters["status"]?.toIntOrNull() ?: 200
    val delayMs = call.request.queryParameters["delayMs"]?.toLongOrNull()?.coerceIn(0L, 60_000L) ?: 0L
    val failTimes = call.request.queryParameters["failTimes"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    val retryCount = call.request.headers["X-VortexMQ-TaskRetryCount"]?.toIntOrNull() ?: 0
    val executionCount = call.request.headers["X-VortexMQ-TaskExecutionCount"]?.toIntOrNull() ?: 1
    val body = runCatching { call.receiveText() }.getOrNull()

    if (delayMs > 0L) {
        delay(delayMs)
    }

    val (effectiveStatus, note) = if (failTimes > 0 && retryCount < failTimes) {
        val failCode = if (requestedStatus in 200..299) 503 else requestedStatus
        failCode to "Falha simulada (${retryCount + 1}/$failTimes falhas programadas antes do sucesso)"
    } else if (failTimes > 0) {
        200 to "Recuperação simulada! Sucesso alcançado após $retryCount retentativa(s) com Exponential Backoff"
    } else {
        requestedStatus to if (requestedStatus in 200..299) {
            "Processado com sucesso pelo Mock Worker (execução #$executionCount)"
        } else {
            "Erro HTTP $requestedStatus simulado pelo Mock Worker"
        }
    }

    val vortexHeaders = call.request.headers.entries()
        .filter { it.key.startsWith("X-VortexMQ-", ignoreCase = true) }
        .associate { it.key to (it.value.firstOrNull() ?: "") }

    val entry = MockWorkerLogEntry(
        id = MockWorkerLogStore.nextId(),
        type = "WORKER_DELIVERY",
        timestampMs = System.currentTimeMillis(),
        method = call.request.httpMethod.value,
        uri = call.request.uri,
        responseStatus = effectiveStatus,
        simulatedDelayMs = delayMs,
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
            "retryCount" to retryCount.toString(),
            "executionCount" to executionCount.toString(),
            "note" to note
        )
    )
}
