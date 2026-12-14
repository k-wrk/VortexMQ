// SPDX-License-Identifier: Apache-2.0
package com.vortexmq

import com.vortexmq.domain.model.DomainValidationException
import com.vortexmq.domain.policy.CronExpression
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CronExpressionTest {

    @Test
    fun `parses 5-field every 5 minutes expression`() {
        val expr = CronExpression.parse("*/5 * * * *")
        val base = ZonedDateTime.of(2026, 6, 15, 10, 2, 30, 0, ZoneId.of("UTC"))
        val nextMs = expr.nextRunAfter(base.toInstant().toEpochMilli(), ZoneId.of("UTC"))
        val next = Instant.ofEpochMilli(nextMs).atZone(ZoneId.of("UTC"))
        assertEquals(10, next.hour)
        assertEquals(5, next.minute)
        assertEquals(0, next.second)
    }

    @Test
    fun `parses specific hour and minute with timezone`() {
        val expr = CronExpression.parse("30 9 * * 1-5")
        val zone = ZoneId.of("America/Sao_Paulo")
        // 2026-06-13 is Saturday -> next weekday run should be Monday 2026-06-15 09:30
        val sat = ZonedDateTime.of(2026, 6, 13, 12, 0, 0, 0, zone)
        val nextMs = expr.nextRunAfter(sat.toInstant().toEpochMilli(), zone)
        val next = Instant.ofEpochMilli(nextMs).atZone(zone)
        assertEquals(15, next.dayOfMonth)
        assertEquals(9, next.hour)
        assertEquals(30, next.minute)
    }

    @Test
    fun `parses @hourly and @every presets`() {
        val hourly = CronExpression.parse("@hourly")
        val base = ZonedDateTime.of(2026, 6, 15, 10, 45, 0, 0, ZoneId.of("UTC"))
        val nextHourly = Instant.ofEpochMilli(hourly.nextRunAfter(base.toInstant().toEpochMilli())).atZone(ZoneId.of("UTC"))
        assertEquals(11, nextHourly.hour)
        assertEquals(0, nextHourly.minute)

        val every30s = CronExpression.parse("@every 30s")
        val nowMs = 1_750_000_010_000L
        val nextEvery = every30s.nextRunAfter(nowMs)
        assertTrue(nextEvery > nowMs)
        assertEquals(0L, nextEvery % 30_000L)
    }

    @Test
    fun `rejects invalid cron expressions`() {
        assertFailsWith<DomainValidationException> { CronExpression.parse("") }
        assertFailsWith<DomainValidationException> { CronExpression.parse("* * *") }
        assertFailsWith<DomainValidationException> { CronExpression.parse("99 * * * *") }
        assertFailsWith<DomainValidationException> { CronExpression.parse("@every 1s") }
        assertFailsWith<DomainValidationException> { CronExpression.parseZone("Invalid/Zone_XYZ") }
    }
}
