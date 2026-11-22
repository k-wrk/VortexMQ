package com.vortexmq.api.routes

import com.vortexmq.api.dto.BulkOperationResponse
import com.vortexmq.api.dto.CreateQueueRequest
import com.vortexmq.api.dto.QueueResponse
import com.vortexmq.api.dto.QueueTombstonesResponse
import com.vortexmq.api.dto.UpdateQueueRequest
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueNotFoundException
import com.vortexmq.domain.model.QueueState
import com.vortexmq.domain.policy.BackoffCalculator
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.TaskRepository
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private val QUEUE_NAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,128}$")

fun Route.queueRoutes(
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine
) {
    fun buildQueueResponse(queue: Queue): QueueResponse {
        val now = System.currentTimeMillis()
        val stats = schedulerEngine.getEnrichedQueueStats(queue)
        val preview = BackoffCalculator.previewSchedule(queue.retryConfig)
        val tombstones = taskRepository.findActiveTombstones(queue.name, now)
        return QueueResponse(
            queue = queue,
            stats = stats,
            backoffSchedulePreview = preview,
            activeTombstonesCount = tombstones.size
        )
    }

    route("/api/v1/queues") {
        // Lista todas as filas com estatísticas em tempo real
        get {
            val queues = queueRepository.findAll().map { buildQueueResponse(it) }
            call.respond(HttpStatusCode.OK, queues)
        }

        // Cria uma nova fila
        post {
            val req = call.receive<CreateQueueRequest>()
            val trimmedName = req.name.trim()
            if (!QUEUE_NAME_REGEX.matches(trimmedName)) {
                throw DomainValidationException(
                    "Nome de fila inválido '$trimmedName'. Use apenas letras, números, '-' ou '_' (máx 128 chars)."
                )
            }
            if (req.tombstoneTtlMs < 0L) {
                throw DomainValidationException("tombstoneTtlMs deve ser >= 0")
            }

            val now = System.currentTimeMillis()
            val queue = Queue(
                name = trimmedName,
                state = QueueState.RUNNING,
                rateLimits = req.rateLimits,
                retryConfig = req.retryConfig,
                circuitBreakerConfig = req.circuitBreakerConfig,
                pushAuthConfig = req.pushAuthConfig,
                deadLetterConfig = req.deadLetterConfig,
                tombstoneTtlMs = req.tombstoneTtlMs,
                createdAtMs = now,
                updatedAtMs = now
            )

            val created = queueRepository.create(queue)
            schedulerEngine.onQueueUpdated(created)
            call.respond(HttpStatusCode.Created, buildQueueResponse(created))
        }

        // Suporte a ações estilo GCP (:pause, :resume, :purge, :replay-dlq, :reset-circuit)
        post("/{nameAndAction}") {
            val raw = call.parameters["nameAndAction"] ?: throw DomainValidationException("Parâmetro ausente")
            if (!raw.contains(":")) {
                throw DomainValidationException("Ação inválida em '$raw'. Esperado '{queueName}:{action}'")
            }
            val queueName = raw.substringBefore(":")
            val action = raw.substringAfter(":")
            handleQueueAction(queueName, action, queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse)
                ?.let { (status, payload) -> call.respond(status, payload) }
        }

        route("/{name}") {
            get {
                val name = call.parameters["name"]!!
                val queue = queueRepository.findByName(name) ?: throw QueueNotFoundException(name)
                call.respond(HttpStatusCode.OK, buildQueueResponse(queue))
            }

            patch {
                val name = call.parameters["name"]!!
                val req = call.receive<UpdateQueueRequest>()
                val now = System.currentTimeMillis()
                val updated = queueRepository.updateConfig(
                    name = name,
                    rateLimits = req.rateLimits,
                    retryConfig = req.retryConfig,
                    circuitBreakerConfig = req.circuitBreakerConfig,
                    pushAuthConfig = req.pushAuthConfig,
                    deadLetterConfig = req.deadLetterConfig,
                    tombstoneTtlMs = req.tombstoneTtlMs,
                    nowMs = now
                ) ?: throw QueueNotFoundException(name)

                schedulerEngine.onQueueUpdated(updated)
                call.respond(HttpStatusCode.OK, buildQueueResponse(updated))
            }

            delete {
                val name = call.parameters["name"]!!
                val deleted = queueRepository.delete(name)
                if (!deleted) throw QueueNotFoundException(name)
                schedulerEngine.onQueueDeleted(name)
                call.respond(
                    HttpStatusCode.OK,
                    BulkOperationResponse(name, 1, "Fila '$name' removida com sucesso.")
                )
            }

            get("/tombstones") {
                val name = call.parameters["name"]!!
                queueRepository.findByName(name) ?: throw QueueNotFoundException(name)
                val now = System.currentTimeMillis()
                val tombstones = taskRepository.findActiveTombstones(name, now)
                call.respond(HttpStatusCode.OK, QueueTombstonesResponse(name, tombstones))
            }

            post("/pause") {
                val name = call.parameters["name"]!!
                val (_, payload) = handleQueueAction(
                    name, "pause", queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse
                )!!
                call.respond(HttpStatusCode.OK, payload)
            }

            post("/resume") {
                val name = call.parameters["name"]!!
                val (_, payload) = handleQueueAction(
                    name, "resume", queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse
                )!!
                call.respond(HttpStatusCode.OK, payload)
            }

            post("/purge") {
                val name = call.parameters["name"]!!
                val (_, payload) = handleQueueAction(
                    name, "purge", queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse
                )!!
                call.respond(HttpStatusCode.OK, payload)
            }

            post("/replay-dlq") {
                val name = call.parameters["name"]!!
                val (_, payload) = handleQueueAction(
                    name, "replay-dlq", queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse
                )!!
                call.respond(HttpStatusCode.OK, payload)
            }

            post("/reset-circuit") {
                val name = call.parameters["name"]!!
                val (_, payload) = handleQueueAction(
                    name, "reset-circuit", queueRepository, taskRepository, schedulerEngine, ::buildQueueResponse
                )!!
                call.respond(HttpStatusCode.OK, payload)
            }
        }
    }
}

private fun handleQueueAction(
    queueName: String,
    action: String,
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    buildQueueResponse: (Queue) -> QueueResponse
): Pair<HttpStatusCode, Any>? {
    val now = System.currentTimeMillis()
    return when (action.lowercase()) {
        "pause" -> {
            val updated = queueRepository.updateState(queueName, QueueState.PAUSED, now)
                ?: throw QueueNotFoundException(queueName)
            schedulerEngine.onQueueUpdated(updated)
            HttpStatusCode.OK to buildQueueResponse(updated)
        }

        "resume" -> {
            val updated = queueRepository.updateState(queueName, QueueState.RUNNING, now)
                ?: throw QueueNotFoundException(queueName)
            schedulerEngine.onQueueUpdated(updated)
            HttpStatusCode.OK to buildQueueResponse(updated)
        }

        "purge" -> {
            queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            val purgedCount = taskRepository.purgeQueue(queueName, now)
            schedulerEngine.notifyWakeUp()
            HttpStatusCode.OK to BulkOperationResponse(
                queueName = queueName,
                affectedCount = purgedCount,
                message = "$purgedCount task(s) agendada(s) cancelada(s) via Purge na fila '$queueName'."
            )
        }

        "replay-dlq" -> {
            queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            val replayed = taskRepository.replayAllDeadLetter(queueName, now)
            schedulerEngine.notifyWakeUp()
            HttpStatusCode.OK to BulkOperationResponse(
                queueName = queueName,
                affectedCount = replayed,
                message = "$replayed task(s) da DLQ reenfileirada(s) para execução imediata na fila '$queueName'."
            )
        }

        "reset-circuit" -> {
            val queue = queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            schedulerEngine.resetCircuitBreaker(queue)
            HttpStatusCode.OK to buildQueueResponse(queue)
        }

        else -> throw DomainValidationException("Ação de fila desconhecida: ':$action'")
    }
}
