package com.vortexmq.api.routes

import com.vortexmq.api.dto.CreateTaskRequest
import com.vortexmq.api.dto.TaskDetailResponse
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.QueueNotFoundException
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAlreadyExistsException
import com.vortexmq.domain.model.TaskNotFoundException
import com.vortexmq.domain.model.TaskState
import com.vortexmq.domain.policy.TraceContext
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.engine.VortexEventHub
import com.vortexmq.engine.VortexMetricsRegistry
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.TaskRepository
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.UUID

private val TASK_NAME_REGEX = Regex("^[a-zA-Z0-9._-]{1,128}$")

fun Route.taskRoutes(
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine
) {
    // Endpoint global de telemetria: lista as tentativas mais recentes de todas as filas
    get("/api/v1/attempts/recent") {
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 35
        val attempts = taskRepository.findRecentAttempts(limit)
        call.respond(HttpStatusCode.OK, attempts)
    }

    route("/api/v1/queues/{queueName}/tasks") {
        // Lista tasks de uma fila com filtro opcional por estado (?state=SCHEDULED|DISPATCHING|SUCCEEDED|DEAD_LETTER|CANCELED)
        get {
            val queueName = call.parameters["queueName"]!!
            queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)

            val stateParam = call.request.queryParameters["state"]?.takeIf { it.isNotBlank() }
            val stateFilter = stateParam?.let {
                runCatching { TaskState.valueOf(it.uppercase()) }.getOrElse {
                    throw DomainValidationException("Estado de task inválido: '$stateParam'")
                }
            }
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 100

            val tasks = taskRepository.findByQueue(queueName, stateFilter, limit)
            call.respond(HttpStatusCode.OK, tasks)
        }

        // Cria uma nova task na fila com verificação transacional de deduplicação (Tombstone) e propagação W3C traceparent
        post {
            val queueName = call.parameters["queueName"]!!
            val queue = queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            val req = call.receive<CreateTaskRequest>()

            val now = System.currentTimeMillis()
            val taskName = req.name?.trim()?.takeIf { it.isNotEmpty() } ?: "task-${UUID.randomUUID()}"

            if (!TASK_NAME_REGEX.matches(taskName)) {
                throw DomainValidationException(
                    "Nome de task inválido '$taskName'. Use apenas letras, números, '.', '-' ou '_' (máx 128 chars)."
                )
            }
            if (req.httpRequest.url.isBlank() ||
                (!req.httpRequest.url.startsWith("http://") && !req.httpRequest.url.startsWith("https://"))
            ) {
                throw DomainValidationException("httpRequest.url deve começar com http:// ou https://")
            }
            if (req.dispatchDeadlineMs !in 100L..600_000L) {
                throw DomainValidationException("dispatchDeadlineMs deve estar entre 100ms e 600000ms (10 min)")
            }

            val scheduleTimeMs = when {
                req.scheduleTimeMs != null -> req.scheduleTimeMs
                req.delaySeconds != null && req.delaySeconds > 0 -> now + (req.delaySeconds * 1_000L)
                else -> now
            }

            // Captura o W3C traceparent do header HTTP, do JSON body ou gera um novo Trace ID distribuído
            val incomingTraceparent = call.request.headers["traceparent"] ?: req.traceparent
            val normalizedTraceparent = TraceContext.normalizeOrCreate(incomingTraceparent)
            val traceId = TraceContext.extractTraceId(normalizedTraceparent)

            val task = Task(
                id = Task.buildId(queueName, taskName),
                queueName = queueName,
                taskName = taskName,
                state = TaskState.SCHEDULED,
                httpRequest = req.httpRequest,
                scheduleTimeMs = scheduleTimeMs,
                dispatchDeadlineMs = req.dispatchDeadlineMs,
                traceparent = normalizedTraceparent,
                attemptCount = 0,
                totalExecutionCount = 0,
                createdAtMs = now
            )

            val created = try {
                taskRepository.createWithTombstone(
                    task = task,
                    tombstoneTtlMs = queue.tombstoneTtlMs,
                    nowMs = now
                )
            } catch (e: TaskAlreadyExistsException) {
                VortexMetricsRegistry.recordTombstoneRejected()
                VortexEventHub.publish(
                    type = "TOMBSTONE_REJECTED",
                    queueName = queueName,
                    taskName = taskName,
                    traceId = traceId,
                    message = "Ingestão bloqueada por Tombstone (HTTP 409): '$taskName' já existe na fila '$queueName'."
                )
                throw e
            }

            VortexMetricsRegistry.recordTaskIngested()
            VortexEventHub.publish(
                type = "TASK_INGESTED",
                queueName = queueName,
                taskName = taskName,
                traceId = traceId,
                message = "Task '$taskName' aceita na fila '$queueName' (traceId=${traceId.take(12)}...)."
            )

            // Acorda o Scheduler imediatamente (se scheduleTimeMs <= now, o disparo ocorre no mesmo milissegundo!)
            schedulerEngine.notifyWakeUp()

            call.response.header("traceparent", created.traceparent)
            call.respond(HttpStatusCode.Created, created)
        }

        // Suporte a ações estilo GCP (:run, :replay)
        post("/{taskAndAction}") {
            val queueName = call.parameters["queueName"]!!
            val raw = call.parameters["taskAndAction"] ?: throw DomainValidationException("Parâmetro ausente")
            if (!raw.contains(":")) {
                throw DomainValidationException("Ação inválida em '$raw'. Esperado '{taskName}:{action}'")
            }
            val taskName = raw.substringBefore(":")
            val action = raw.substringAfter(":")

            val updated = handleTaskAction(queueName, taskName, action, queueRepository, taskRepository, schedulerEngine)
            val attempts = taskRepository.findAttemptsByTask(updated.id)
            call.respond(HttpStatusCode.OK, TaskDetailResponse(updated, attempts))
        }

        route("/{taskName}") {
            // Detalhes completos da task + histórico de tentativas (TaskAttempt)
            get {
                val queueName = call.parameters["queueName"]!!
                val taskName = call.parameters["taskName"]!!
                val task = taskRepository.findByQueueAndName(queueName, taskName)
                    ?: throw TaskNotFoundException(queueName, taskName)
                val attempts = taskRepository.findAttemptsByTask(task.id)
                call.respond(HttpStatusCode.OK, TaskDetailResponse(task, attempts))
            }

            // Cancela a task (mantendo a Tombstone ativa para preservar a garantia de deduplicação)
            delete {
                val queueName = call.parameters["queueName"]!!
                val taskName = call.parameters["taskName"]!!
                val now = System.currentTimeMillis()
                val canceled = taskRepository.cancelTask(queueName, taskName, now)
                    ?: throw TaskNotFoundException(queueName, taskName)
                schedulerEngine.notifyWakeUp()
                call.respond(HttpStatusCode.OK, canceled)
            }

            post("/run") {
                val queueName = call.parameters["queueName"]!!
                val taskName = call.parameters["taskName"]!!
                val updated = handleTaskAction(queueName, taskName, "run", queueRepository, taskRepository, schedulerEngine)
                val attempts = taskRepository.findAttemptsByTask(updated.id)
                call.respond(HttpStatusCode.OK, TaskDetailResponse(updated, attempts))
            }

            post("/replay") {
                val queueName = call.parameters["queueName"]!!
                val taskName = call.parameters["taskName"]!!
                val updated = handleTaskAction(queueName, taskName, "replay", queueRepository, taskRepository, schedulerEngine)
                val attempts = taskRepository.findAttemptsByTask(updated.id)
                call.respond(HttpStatusCode.OK, TaskDetailResponse(updated, attempts))
            }
        }
    }
}

private fun handleTaskAction(
    queueName: String,
    taskName: String,
    action: String,
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine
): Task {
    queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
    val now = System.currentTimeMillis()

    val updated = when (action.lowercase()) {
        "run" -> taskRepository.forceScheduleNow(queueName, taskName, now)
            ?: throw TaskNotFoundException(queueName, taskName)

        "replay" -> taskRepository.replayTask(queueName, taskName, now)
            ?: throw TaskNotFoundException(queueName, taskName)

        else -> throw DomainValidationException("Ação desconhecida para task: ':$action'")
    }

    schedulerEngine.notifyWakeUp()
    return updated
}
