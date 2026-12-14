// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.infrastructure.persistence

import com.vortexmq.domain.model.HttpMethodType
import com.vortexmq.domain.model.HttpRequestSpec
import com.vortexmq.domain.model.Schedule
import com.vortexmq.domain.model.ScheduleAlreadyExistsException
import com.vortexmq.domain.model.ScheduleNotFoundException
import com.vortexmq.domain.model.ScheduleState
import com.vortexmq.port.ScheduleRepository
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

class SqliteScheduleRepository(private val database: Database) : ScheduleRepository {
    private val json = Json { ignoreUnknownKeys = true }

    override fun create(schedule: Schedule): Schedule = transaction(database) {
        val exists = SchedulesTable.selectAll()
            .where { SchedulesTable.name eq schedule.name }
            .count() > 0
        if (exists) {
            throw ScheduleAlreadyExistsException(schedule.name)
        }

        SchedulesTable.insert {
            it[name] = schedule.name
            it[queueName] = schedule.queueName
            it[cronExpression] = schedule.cronExpression
            it[timezone] = schedule.timezone
            it[state] = schedule.state.name
            it[httpMethod] = schedule.httpRequest.method.name
            it[targetUrl] = schedule.httpRequest.url
            it[headersJson] = json.encodeToString(schedule.httpRequest.headers)
            it[body] = schedule.httpRequest.body
            it[priority] = schedule.priority
            it[dispatchDeadlineMs] = schedule.dispatchDeadlineMs
            it[nextRunAtMs] = schedule.nextRunAtMs
            it[lastRunAtMs] = schedule.lastRunAtMs
            it[lastTaskId] = schedule.lastTaskId
            it[createdAtMs] = schedule.createdAtMs
            it[updatedAtMs] = schedule.updatedAtMs
        }
        schedule
    }

    override fun findByName(name: String): Schedule? = transaction(database) {
        SchedulesTable.selectAll()
            .where { SchedulesTable.name eq name }
            .singleOrNull()
            ?.toSchedule()
    }

    override fun findAll(): List<Schedule> = transaction(database) {
        SchedulesTable.selectAll()
            .orderBy(SchedulesTable.createdAtMs to SortOrder.DESC)
            .map { it.toSchedule() }
    }

    override fun update(schedule: Schedule): Schedule = transaction(database) {
        val updated = SchedulesTable.update({ SchedulesTable.name eq schedule.name }) {
            it[queueName] = schedule.queueName
            it[cronExpression] = schedule.cronExpression
            it[timezone] = schedule.timezone
            it[state] = schedule.state.name
            it[httpMethod] = schedule.httpRequest.method.name
            it[targetUrl] = schedule.httpRequest.url
            it[headersJson] = json.encodeToString(schedule.httpRequest.headers)
            it[body] = schedule.httpRequest.body
            it[priority] = schedule.priority
            it[dispatchDeadlineMs] = schedule.dispatchDeadlineMs
            it[nextRunAtMs] = schedule.nextRunAtMs
            it[lastRunAtMs] = schedule.lastRunAtMs
            it[lastTaskId] = schedule.lastTaskId
            it[updatedAtMs] = schedule.updatedAtMs
        }
        if (updated == 0) throw ScheduleNotFoundException(schedule.name)
        schedule
    }

    override fun delete(name: String): Boolean = transaction(database) {
        SchedulesTable.deleteWhere { SchedulesTable.name eq name } > 0
    }

    override fun findDueActiveSchedules(nowMs: Long, limit: Int): List<Schedule> = transaction(database) {
        SchedulesTable.selectAll()
            .where {
                (SchedulesTable.state eq ScheduleState.ACTIVE.name) and
                    (SchedulesTable.nextRunAtMs lessEq nowMs)
            }
            .orderBy(SchedulesTable.nextRunAtMs to SortOrder.ASC)
            .limit(limit)
            .map { it.toSchedule() }
    }

    override fun findNextActiveRunTimeMs(): Long? = transaction(database) {
        SchedulesTable.selectAll()
            .where { SchedulesTable.state eq ScheduleState.ACTIVE.name }
            .orderBy(SchedulesTable.nextRunAtMs to SortOrder.ASC)
            .limit(1)
            .singleOrNull()
            ?.get(SchedulesTable.nextRunAtMs)
    }

    override fun markExecuted(name: String, executedAtMs: Long, nextRunAtMs: Long, lastTaskId: String?) {
        transaction(database) {
            SchedulesTable.update({ SchedulesTable.name eq name }) {
                it[SchedulesTable.lastRunAtMs] = executedAtMs
                it[SchedulesTable.nextRunAtMs] = nextRunAtMs
                it[SchedulesTable.lastTaskId] = lastTaskId
                it[SchedulesTable.updatedAtMs] = executedAtMs
            }
        }
    }

    private fun ResultRow.toSchedule(): Schedule {
        val headersMap = runCatching {
            json.decodeFromString<Map<String, String>>(this[SchedulesTable.headersJson])
        }.getOrDefault(emptyMap())

        return Schedule(
            name = this[SchedulesTable.name],
            queueName = this[SchedulesTable.queueName],
            cronExpression = this[SchedulesTable.cronExpression],
            timezone = this[SchedulesTable.timezone],
            state = ScheduleState.valueOf(this[SchedulesTable.state]),
            httpRequest = HttpRequestSpec(
                method = HttpMethodType.valueOf(this[SchedulesTable.httpMethod]),
                url = this[SchedulesTable.targetUrl],
                headers = headersMap,
                body = this[SchedulesTable.body]
            ),
            priority = this[SchedulesTable.priority],
            dispatchDeadlineMs = this[SchedulesTable.dispatchDeadlineMs],
            nextRunAtMs = this[SchedulesTable.nextRunAtMs],
            lastRunAtMs = this[SchedulesTable.lastRunAtMs],
            lastTaskId = this[SchedulesTable.lastTaskId],
            createdAtMs = this[SchedulesTable.createdAtMs],
            updatedAtMs = this[SchedulesTable.updatedAtMs]
        )
    }
}
