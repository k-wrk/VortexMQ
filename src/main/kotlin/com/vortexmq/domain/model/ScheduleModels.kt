// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class ScheduleState {
    ACTIVE,
    PAUSED
}

@Serializable
data class Schedule(
    val name: String,
    val queueName: String,
    val cronExpression: String,
    val timezone: String = "UTC",
    val state: ScheduleState = ScheduleState.ACTIVE,
    val httpRequest: HttpRequestSpec,
    val priority: Int = 0,
    val dispatchDeadlineMs: Long = 30_000L,
    val nextRunAtMs: Long,
    val lastRunAtMs: Long? = null,
    val lastTaskId: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

class ScheduleAlreadyExistsException(name: String) :
    RuntimeException("Schedule '$name' already exists.")

class ScheduleNotFoundException(name: String) :
    RuntimeException("Schedule '$name' not found.")
