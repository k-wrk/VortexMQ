// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.port

import com.vortexmq.domain.model.Schedule

interface ScheduleRepository {
    fun create(schedule: Schedule): Schedule
    fun findByName(name: String): Schedule?
    fun findAll(): List<Schedule>
    fun update(schedule: Schedule): Schedule
    fun delete(name: String): Boolean
    fun findDueActiveSchedules(nowMs: Long, limit: Int = 50): List<Schedule>
    fun findNextActiveRunTimeMs(): Long?
    fun markExecuted(name: String, executedAtMs: Long, nextRunAtMs: Long, lastTaskId: String?)
}
