// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.api.routes

import com.vortexmq.api.dto.ApiErrorResponse
import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.QueueNotFoundException
import com.vortexmq.domain.model.Schedule
import com.vortexmq.domain.model.ScheduleNotFoundException
import com.vortexmq.domain.model.ScheduleState
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskState
import com.vortexmq.domain.policy.CronExpression
import com.vortexmq.domain.policy.TraceContext
import com.vortexmq.engine.TaskSchedulerEngine
import com.vortexmq.engine.VortexEventHub
import com.vortexmq.port.QueueRepository
import com.vortexmq.port.ScheduleRepository
import com.vortexmq.port.TaskRepository
import com.vortexmq.security.HeaderSanitizer
import com.vortexmq.security.TargetUrlValidator
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

private val SCHEDULE_NAME_REGEX = Regex("^[a-zA-Z0-9._-]{1,128}$")

@Serializable
data class CreateScheduleRequest(
    val name: String,
    val queueName: String,
    val cronExpression: String,
    val timezone: String = "UTC",
    val state: ScheduleState = ScheduleState.ACTIVE,
    val httpRequest: HttpRequestSpec,
    val priority: Int = 0,
    val dispatchDeadlineMs: Long = 30_000L
)

@Serializable
data class UpdateScheduleRequest(
    val queueName: String? = null,
    val cronExpression: String? = null,
    val timezone: String? = null,
    val state: ScheduleState? = null,
    val httpRequest: HttpRequestSpec? = null,
    val priority: Int? = null,
    val dispatchDeadlineMs: Long? = null
)

@Serializable
data class TriggerScheduleResponse(
    val scheduleName: String,
    val task: Task
)

fun Route.scheduleRoutes(
    scheduleRepository: ScheduleRepository?,
    queueRepository: QueueRepository,
    taskRepository: TaskRepository,
    schedulerEngine: TaskSchedulerEngine,
    urlValidator: TargetUrlValidator
) {
    route("/api/v1/schedules") {
        get {
            val repo = scheduleRepository ?: run {
                call.respond(HttpStatusCode.OK, emptyList<Schedule>())
                return@get
            }
            call.respond(HttpStatusCode.OK, repo.findAll())
        }

        post {
            val repo = scheduleRepository ?: run {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ApiErrorResponse("SCHEDULES_UNAVAILABLE", 503, "Schedule storage is not enabled.")
                )
                return@post
            }
            val req = call.receive<CreateScheduleRequest>()
            if (!SCHEDULE_NAME_REGEX.matches(req.name)) {
                throw DomainValidationException(
                    "Invalid schedule name '${req.name}'. Use 1..128 alphanumeric, '.', '_' or '-' characters."
                )
            }
            queueRepository.findByName(req.queueName) ?: throw QueueNotFoundException(req.queueName)
            urlValidator.validate(req.httpRequest.url, "httpRequest.url")
            HeaderSanitizer.validate(req.httpRequest.headers)

            val parsedCron = CronExpression.parse(req.cronExpression)
            val zone = CronExpression.parseZone(req.timezone)
            val now = System.currentTimeMillis()
            val nextRunAtMs = parsedCron.nextRunAfter(now, zone)

            val schedule = Schedule(
                name = req.name,
                queueName = req.queueName,
                cronExpression = req.cronExpression.trim(),
                timezone = zone.id,
                state = req.state,
                httpRequest = req.httpRequest,
                priority = req.priority.coerceIn(-100, 100),
                dispatchDeadlineMs = req.dispatchDeadlineMs.coerceIn(1_000L, 600_000L),
                nextRunAtMs = nextRunAtMs,
                createdAtMs = now,
                updatedAtMs = now
            )

            val created = repo.create(schedule)
            schedulerEngine.notifyWakeUp()
            call.respond(HttpStatusCode.Created, created)
        }

        get("/{name}") {
            val repo = scheduleRepository ?: throw ScheduleNotFoundException(call.parameters["name"] ?: "")
            val name = call.parameters["name"]!!
            val schedule = repo.findByName(name) ?: throw ScheduleNotFoundException(name)
            call.respond(HttpStatusCode.OK, schedule)
        }

        patch("/{name}") {
            val repo = scheduleRepository ?: throw ScheduleNotFoundException(call.parameters["name"] ?: "")
            val name = call.parameters["name"]!!
            val existing = repo.findByName(name) ?: throw ScheduleNotFoundException(name)
            val req = call.receive<UpdateScheduleRequest>()

            val targetQueue = req.queueName ?: existing.queueName
            queueRepository.findByName(targetQueue) ?: throw QueueNotFoundException(targetQueue)

            val targetHttp = req.httpRequest ?: existing.httpRequest
            urlValidator.validate(targetHttp.url, "httpRequest.url")
            HeaderSanitizer.validate(targetHttp.headers)

            val targetCron = req.cronExpression?.trim() ?: existing.cronExpression
            val targetTz = req.timezone?.trim()?.ifEmpty { "UTC" } ?: existing.timezone
            val parsedCron = CronExpression.parse(targetCron)
            val zone = CronExpression.parseZone(targetTz)

            val now = System.currentTimeMillis()
            val nextRunAtMs = if (
                req.cronExpression != null ||
                req.timezone != null ||
                (existing.state == ScheduleState.PAUSED && req.state == ScheduleState.ACTIVE)
            ) {
                parsedCron.nextRunAfter(now, zone)
            } else {
                existing.nextRunAtMs
            }

            val updated = existing.copy(
                queueName = targetQueue,
                cronExpression = targetCron,
                timezone = zone.id,
                state = req.state ?: existing.state,
                httpRequest = targetHttp,
                priority = (req.priority ?: existing.priority).coerceIn(-100, 100),
                dispatchDeadlineMs = (req.dispatchDeadlineMs ?: existing.dispatchDeadlineMs).coerceIn(1_000L, 600_000L),
                nextRunAtMs = nextRunAtMs,
                updatedAtMs = now
            )

            repo.update(updated)
            schedulerEngine.notifyWakeUp()
            call.respond(HttpStatusCode.OK, updated)
        }

        delete("/{name}") {
            val repo = scheduleRepository ?: throw ScheduleNotFoundException(call.parameters["name"] ?: "")
            val name = call.parameters["name"]!!
            if (!repo.delete(name)) {
                throw ScheduleNotFoundException(name)
            }
            call.respond(HttpStatusCode.OK, mapOf("name" to name, "status" to "DELETED"))
        }

        // Action endpoint: POST /api/v1/schedules/{name}:trigger
        post("/{nameAndAction}") {
            val repo = scheduleRepository ?: throw ScheduleNotFoundException(call.parameters["nameAndAction"] ?: "")
            val raw = call.parameters["nameAndAction"] ?: throw DomainValidationException("Missing schedule name.")
            if (!raw.endsWith(":trigger")) {
                throw DomainValidationException("Unsupported action on '$raw'. Use ':trigger'.")
            }
            val name = raw.removeSuffix(":trigger")
            val schedule = repo.findByName(name) ?: throw ScheduleNotFoundException(name)
            val queue = queueRepository.findByName(schedule.queueName) ?: throw QueueNotFoundException(schedule.queueName)

            val now = System.currentTimeMillis()
            val taskName = "sched-${schedule.name}-manual-${now}".take(128)
            val task = Task(
                id = "${queue.name}:$taskName",
                queueName = queue.name,
                taskName = taskName,
                state = TaskState.SCHEDULED,
                httpRequest = schedule.httpRequest,
                priority = schedule.priority,
                scheduleTimeMs = now,
                dispatchDeadlineMs = schedule.dispatchDeadlineMs,
                traceparent = TraceContext.normalizeOrCreate(null),
                createdAtMs = now
            )

            val created = taskRepository.createWithTombstone(task, queue.tombstoneTtlMs, now)
            repo.markExecuted(schedule.name, now, schedule.nextRunAtMs, created.id)
            VortexEventHub.publish(
                type = "SCHEDULE_TRIGGERED",
                queueName = queue.name,
                taskName = created.taskName,
                traceId = TraceContext.extractTraceId(created.traceparent),
                message = "Schedule '${schedule.name}' manually triggered -> task '${created.taskName}'."
            )
            schedulerEngine.notifyWakeUp()
            call.respond(HttpStatusCode.Created, TriggerScheduleResponse(schedule.name, created))
        }
    }
}
