// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.api.routes

import com.vortexmq.api.dto.BatchCreateTasksRequest
import com.vortexmq.api.dto.BatchCreateTasksResponse
import com.vortexmq.api.dto.BatchTaskError
import com.vortexmq.api.dto.BulkOperationResponse
import com.vortexmq.api.dto.CreateTaskRequest
import com.vortexmq.api.dto.FailureGroupResponse
import com.vortexmq.api.dto.ReplayBatchRequest
import com.vortexmq.api.dto.TaskDetailResponse
import com.vortexmq.config.VortexConfig
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.Queue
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
import com.vortexmq.security.HeaderSanitizer
import com.vortexmq.security.TargetUrlValidator
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.nio.charset.StandardCharsets
import java.util.UUID

private val TASK_NAME_REGEX = Regex("^[a-zA-Z0-9._-]{1,128}$")

fun Route.taskRoutes(
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    config: VortexConfig = VortexConfig.forDevelopment(),
    urlValidator: TargetUrlValidator = TargetUrlValidator(config)
) {
    // Global telemetry endpoint: list recent dispatch attempts across all queues
    get("/api/v1/attempts/recent") {
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 35
        val attempts = taskRepository.findRecentAttempts(limit)
        call.respond(HttpStatusCode.OK, attempts)
    }

    // Grouped failures across all queues, for the Failures screen
    get("/api/v1/failures") {
        val groups = mutableListOf<FailureGroupResponse>()
        for (queue in queueRepository.findAll()) {
            val deadTasks = taskRepository.findByQueue(queue.name, TaskState.DEAD_LETTER, 500)
            if (deadTasks.isEmpty()) continue
            val grouped = deadTasks.groupBy { task ->
                val status = task.lastStatusCode
                val errorLabel = if (status != null) {
                    "HTTP $status"
                } else {
                    task.lastErrorMessage
                        ?.lineSequence()
                        ?.firstOrNull()
                        ?.trim()
                        ?.take(80)
                        ?.ifBlank { "Unknown error" }
                        ?: "Unknown error"
                }
                Triple(task.httpRequest.method.name, task.httpRequest.url, errorLabel)
            }
            grouped.forEach { (key, tasks) ->
                val lastSeen = tasks.maxOf { it.completedAtMs ?: it.lastAttemptAtMs ?: it.createdAtMs }
                groups.add(
                    FailureGroupResponse(
                        queueName = queue.name,
                        method = key.first,
                        url = key.second,
                        errorLabel = key.third,
                        lastSeenAtMs = lastSeen,
                        tasks = tasks.sortedByDescending { it.completedAtMs ?: it.lastAttemptAtMs ?: it.createdAtMs }
                    )
                )
            }
        }
        val sorted = groups.sortedWith(
            compareByDescending<FailureGroupResponse> { it.tasks.size }.thenByDescending { it.lastSeenAtMs }
        )
        call.respond(HttpStatusCode.OK, sorted)
    }

    route("/api/v1/queues/{queueName}/tasks") {
        // List tasks in a queue with optional state filter
        get {
            val queueName = call.parameters["queueName"]!!
            queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)

            val stateParam = call.request.queryParameters["state"]?.takeIf { it.isNotBlank() }
            val stateFilter = stateParam?.let {
                runCatching { TaskState.valueOf(it.uppercase()) }.getOrElse {
                    throw DomainValidationException("Invalid task state: '$stateParam'.")
                }
            }
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 100

            val tasks = taskRepository.findByQueue(queueName, stateFilter, limit)
            call.respond(HttpStatusCode.OK, tasks)
        }

        // Create a task with transactional Tombstone deduplication and W3C traceparent propagation
        post {
            val queueName = call.parameters["queueName"]!!
            val queue = queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            val req = call.receive<CreateTaskRequest>()

            val created = ingestSingleTask(
                queue = queue,
                req = req,
                incomingHeaderTraceparent = call.request.headers["traceparent"],
                taskRepository = taskRepository,
                config = config,
                urlValidator = urlValidator
            )

            schedulerEngine.notifyWakeUp()

            call.response.header("traceparent", created.traceparent)
            call.respond(HttpStatusCode.Created, created)
        }

        // Batch ingestion: POST /api/v1/queues/{queueName}/tasks/batch
        post("/batch") {
            handleBatchIngestion(call, queueRepository, taskRepository, schedulerEngine, config, urlValidator)
        }

        // Bulk replay of a selected set of failed tasks
        post("/replay-batch") {
            val queueName = call.parameters["queueName"]!!
            queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
            val req = call.receive<ReplayBatchRequest>()
            val now = System.currentTimeMillis()
            var replayed = 0
            for (taskName in req.taskNames.distinct()) {
                val updated = runCatching { taskRepository.replayTask(queueName, taskName, now) }.getOrNull()
                if (updated != null) replayed++
            }
            schedulerEngine.notifyWakeUp()
            call.respond(
                HttpStatusCode.OK,
                BulkOperationResponse(
                    queueName = queueName,
                    affectedCount = replayed,
                    message = "Re-enqueued $replayed failed task(s) for retry in queue '$queueName'."
                )
            )
        }

        // GCP Cloud Tasks-style actions (:run, :replay)
        post("/{taskAndAction}") {
            val queueName = call.parameters["queueName"]!!
            val raw = call.parameters["taskAndAction"] ?: throw DomainValidationException("Missing path parameter.")
            if (!raw.contains(":")) {
                throw DomainValidationException("Invalid action in '$raw'. Expected '{taskName}:{action}'.")
            }
            val taskName = raw.substringBefore(":")
            val action = raw.substringAfter(":")

            val updated = handleTaskAction(queueName, taskName, action, queueRepository, taskRepository, schedulerEngine)
            val attempts = taskRepository.findAttemptsByTask(updated.id)
            call.respond(HttpStatusCode.OK, TaskDetailResponse(updated, attempts))
        }

        route("/{taskName}") {
            get {
                val queueName = call.parameters["queueName"]!!
                val taskName = call.parameters["taskName"]!!
                val task = taskRepository.findByQueueAndName(queueName, taskName)
                    ?: throw TaskNotFoundException(queueName, taskName)
                val attempts = taskRepository.findAttemptsByTask(task.id)
                call.respond(HttpStatusCode.OK, TaskDetailResponse(task, attempts))
            }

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

private suspend fun handleBatchIngestion(
    call: ApplicationCall,
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    config: VortexConfig,
    urlValidator: TargetUrlValidator
) {
    val queueName = call.parameters["queueName"]!!
    val queue = queueRepository.findByName(queueName) ?: throw QueueNotFoundException(queueName)
    val batchReq = call.receive<BatchCreateTasksRequest>()

    if (batchReq.tasks.isEmpty() || batchReq.tasks.size > config.maxBatchSize) {
        throw DomainValidationException("Batch must contain between 1 and ${config.maxBatchSize} tasks.")
    }

    val createdList = mutableListOf<Task>()
    val errorsList = mutableListOf<BatchTaskError>()
    val headerTrace = call.request.headers["traceparent"]

    for (req in batchReq.tasks) {
        try {
            val created = ingestSingleTask(queue, req, headerTrace, taskRepository, config, urlValidator)
            createdList.add(created)
        } catch (e: Exception) {
            errorsList.add(BatchTaskError(req.name, e.message ?: "Failed to create task."))
        }
    }

    if (createdList.isNotEmpty()) {
        schedulerEngine.notifyWakeUp()
    }

    val status = if (createdList.isNotEmpty()) HttpStatusCode.Created else HttpStatusCode.Conflict
    call.respond(
        status,
        BatchCreateTasksResponse(
            queueName = queueName,
            createdCount = createdList.size,
            rejectedCount = errorsList.size,
            createdTasks = createdList,
            errors = errorsList
        )
    )
}

private fun ingestSingleTask(
    queue: Queue,
    req: CreateTaskRequest,
    incomingHeaderTraceparent: String?,
    taskRepository: TaskRepository,
    config: VortexConfig,
    urlValidator: TargetUrlValidator
): Task {
    val queueName = queue.name
    val now = System.currentTimeMillis()
    val taskName = req.name?.trim()?.takeIf { it.isNotEmpty() } ?: "task-${UUID.randomUUID()}"

    if (!TASK_NAME_REGEX.matches(taskName)) {
        throw DomainValidationException(
            "Invalid task name '$taskName'. Use only letters, numbers, '.', '-' or '_' (max 128 chars)."
        )
    }

    urlValidator.validate(req.httpRequest.url, "httpRequest.url")
    HeaderSanitizer.validate(req.httpRequest.headers)

    val bodySize = req.httpRequest.body?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
    if (bodySize > config.maxPayloadBytes) {
        throw DomainValidationException(
            "Task payload size ($bodySize bytes) exceeds maximum allowed (${config.maxPayloadBytes} bytes)."
        )
    }

    if (req.dispatchDeadlineMs !in 100L..600_000L) {
        throw DomainValidationException("dispatchDeadlineMs must be between 100ms and 600000ms (10 min).")
    }
    if (req.priority !in -100..100) {
        throw DomainValidationException("priority must be between -100 and 100.")
    }

    val scheduleTimeMs = when {
        req.scheduleTimeMs != null -> req.scheduleTimeMs
        req.delaySeconds != null && req.delaySeconds > 0 -> now + (req.delaySeconds * 1_000L)
        else -> now
    }

    val normalizedTraceparent = TraceContext.normalizeOrCreate(req.traceparent ?: incomingHeaderTraceparent)
    val traceId = TraceContext.extractTraceId(normalizedTraceparent)

    val task = Task(
        id = Task.buildId(queueName, taskName),
        queueName = queueName,
        taskName = taskName,
        state = TaskState.SCHEDULED,
        httpRequest = req.httpRequest,
        priority = req.priority,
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
            message = "Ingestion blocked by Tombstone (HTTP 409): '$taskName' already exists in queue '$queueName'."
        )
        throw e
    }

    VortexMetricsRegistry.recordTaskIngested()
    VortexEventHub.publish(
        type = "TASK_INGESTED",
        queueName = queueName,
        taskName = taskName,
        traceId = traceId,
        message = "Task '$taskName' (priority=${req.priority}) accepted into queue '$queueName'."
    )

    return created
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

        else -> throw DomainValidationException("Unknown task action: ':$action'.")
    }

    schedulerEngine.notifyWakeUp()
    return updated
}
