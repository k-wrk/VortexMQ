package com.vortexmq.api.dto

import com.vortexmq.domain.model.CircuitBreakerConfig
import com.vortexmq.domain.model.DeadLetterConfig
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.PushAuthConfig
import com.vortexmq.domain.model.Queue
import com.vortexmq.domain.model.QueueStats
import com.vortexmq.domain.model.RateLimits
import com.vortexmq.domain.model.RetryConfig
import com.vortexmq.domain.model.Task
import com.vortexmq.domain.model.TaskAttempt
import com.vortexmq.domain.policy.BackoffStepPreview
import com.vortexmq.port.TombstoneInfo
import kotlinx.serialization.Serializable

@Serializable
data class CreateQueueRequest(
    val name: String,
    val rateLimits: RateLimits = RateLimits(),
    val retryConfig: RetryConfig = RetryConfig(),
    val circuitBreakerConfig: CircuitBreakerConfig = CircuitBreakerConfig(),
    val pushAuthConfig: PushAuthConfig = PushAuthConfig(),
    val deadLetterConfig: DeadLetterConfig = DeadLetterConfig(),
    val tombstoneTtlMs: Long = 3_600_000L
)

@Serializable
data class UpdateQueueRequest(
    val rateLimits: RateLimits? = null,
    val retryConfig: RetryConfig? = null,
    val circuitBreakerConfig: CircuitBreakerConfig? = null,
    val pushAuthConfig: PushAuthConfig? = null,
    val deadLetterConfig: DeadLetterConfig? = null,
    val tombstoneTtlMs: Long? = null
)

@Serializable
data class QueueResponse(
    val queue: Queue,
    val stats: QueueStats,
    val backoffSchedulePreview: List<BackoffStepPreview>,
    val activeTombstonesCount: Int = 0
)

@Serializable
data class CreateTaskRequest(
    val name: String? = null,
    val priority: Int = 0,
    val scheduleTimeMs: Long? = null,
    val delaySeconds: Long? = null,
    val dispatchDeadlineMs: Long = 30_000L,
    val traceparent: String? = null,
    val httpRequest: HttpRequestSpec
)

@Serializable
data class BatchCreateTasksRequest(
    val tasks: List<CreateTaskRequest>
)

@Serializable
data class BatchTaskError(
    val taskName: String?,
    val reason: String
)

@Serializable
data class BatchCreateTasksResponse(
    val queueName: String,
    val createdCount: Int,
    val rejectedCount: Int,
    val createdTasks: List<Task>,
    val errors: List<BatchTaskError>
)

@Serializable
data class TaskDetailResponse(
    val task: Task,
    val attempts: List<TaskAttempt>
)

@Serializable
data class BulkOperationResponse(
    val queueName: String,
    val affectedCount: Int,
    val message: String
)

@Serializable
data class QueueTombstonesResponse(
    val queueName: String,
    val tombstones: List<TombstoneInfo>
)

@Serializable
data class FailureGroupResponse(
    val queueName: String,
    val method: String,
    val url: String,
    val errorLabel: String,
    val lastSeenAtMs: Long,
    val tasks: List<Task>
)

@Serializable
data class ReplayBatchRequest(
    val taskNames: List<String>
)

@Serializable
data class ApiErrorResponse(
    val error: String,
    val code: Int,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis()
)
