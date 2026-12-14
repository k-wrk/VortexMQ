// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.domain.policy

import com.vortexmq.domain.model.DomainValidationException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Lightweight, zero-dependency 5-field Cron expression parser + interval presets.
 *
 * Supported formats:
 * - Standard 5-field cron: `<minute> <hour> <day-of-month> <month> <day-of-week>`
 *   - Supports wildcards, step intervals, ranges (`a-b`, `a-b/step`), and lists (`a,b,c`)
 *   - Day-of-week: `0` or `7` = Sunday, `1` = Monday ... `6` = Saturday
 * - Presets: `@hourly`, `@daily`, `@weekly`, `@monthly`, `@yearly`
 * - Fixed intervals: `@every 30s`, `@every 5m`, `@every 2h`
 */
sealed class CronExpression(val raw: String) {
    abstract fun nextRunAfter(fromMs: Long, zoneId: ZoneId = ZoneId.of("UTC")): Long

    class FixedInterval(raw: String, val intervalMs: Long) : CronExpression(raw) {
        override fun nextRunAfter(fromMs: Long, zoneId: ZoneId): Long {
            val nextBucket = ((fromMs / intervalMs) + 1L) * intervalMs
            return nextBucket
        }
    }

    class FiveField(
        raw: String,
        private val minutes: Set<Int>,
        private val hours: Set<Int>,
        private val daysOfMonth: Set<Int>,
        private val months: Set<Int>,
        private val daysOfWeek: Set<Int>,
        private val domWildcard: Boolean,
        private val dowWildcard: Boolean
    ) : CronExpression(raw) {
        override fun nextRunAfter(fromMs: Long, zoneId: ZoneId): Long {
            var candidate = Instant.ofEpochMilli(fromMs)
                .atZone(zoneId)
                .truncatedTo(ChronoUnit.MINUTES)
                .plusMinutes(1)

            val maxYear = candidate.year + 5
            while (candidate.year <= maxYear) {
                if (candidate.monthValue !in months) {
                    candidate = candidate.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0)
                    continue
                }
                if (!matchesDay(candidate)) {
                    candidate = candidate.plusDays(1).withHour(0).withMinute(0)
                    continue
                }
                if (candidate.hour !in hours) {
                    candidate = candidate.plusHours(1).withMinute(0)
                    continue
                }
                if (candidate.minute !in minutes) {
                    candidate = candidate.plusMinutes(1)
                    continue
                }
                return candidate.toInstant().toEpochMilli()
            }
            throw DomainValidationException("Cron expression '$raw' has no matching run within the next 5 years.")
        }

        private fun matchesDay(dt: ZonedDateTime): Boolean {
            val domMatch = dt.dayOfMonth in daysOfMonth
            // java.time DayOfWeek: MONDAY=1..SUNDAY=7 -> convert Sunday to 0
            val dow = dt.dayOfWeek.value % 7
            val dowMatch = dow in daysOfWeek
            return when {
                domWildcard && dowWildcard -> true
                domWildcard -> dowMatch
                dowWildcard -> domMatch
                else -> domMatch || dowMatch
            }
        }
    }

    companion object {
        private val EVERY_REGEX = Regex("^@every\\s+(\\d+)([smh])$", RegexOption.IGNORE_CASE)

        fun parse(expression: String): CronExpression {
            val trimmed = expression.trim()
            if (trimmed.isEmpty()) {
                throw DomainValidationException("Cron expression cannot be blank.")
            }

            if (trimmed.startsWith("@")) {
                val lower = trimmed.lowercase()
                return when (lower) {
                    "@yearly", "@annually" -> parseFiveField(trimmed, "0 0 1 1 *")
                    "@monthly" -> parseFiveField(trimmed, "0 0 1 * *")
                    "@weekly" -> parseFiveField(trimmed, "0 0 * * 0")
                    "@daily", "@midnight" -> parseFiveField(trimmed, "0 0 * * *")
                    "@hourly" -> parseFiveField(trimmed, "0 * * * *")
                    else -> {
                        val match = EVERY_REGEX.matchEntire(lower)
                            ?: throw DomainValidationException(
                                "Unsupported cron preset '$expression'. Use 5-field cron, @hourly/@daily/@weekly/@monthly, or @every <N><s|m|h>."
                            )
                        val amount = match.groupValues[1].toLongOrNull()
                            ?: throw DomainValidationException("Invalid interval in '$expression'.")
                        val unit = match.groupValues[2]
                        val multiplier = when (unit) {
                            "s" -> 1_000L
                            "m" -> 60_000L
                            "h" -> 3_600_000L
                            else -> throw DomainValidationException("Unsupported unit '$unit' in '$expression'.")
                        }
                        val intervalMs = amount * multiplier
                        if (intervalMs < 5_000L) {
                            throw DomainValidationException("Minimum @every interval is 5s (got '$expression').")
                        }
                        FixedInterval(trimmed, intervalMs)
                    }
                }
            }

            return parseFiveField(trimmed, trimmed)
        }

        fun parseZone(timezone: String): ZoneId {
            val clean = timezone.trim().ifEmpty { "UTC" }
            return try {
                ZoneId.of(clean)
            } catch (_: Exception) {
                throw DomainValidationException("Invalid IANA timezone '$timezone'.")
            }
        }

        private fun parseFiveField(raw: String, normalized: String): FiveField {
            val parts = normalized.split(Regex("\\s+"))
            if (parts.size != 5) {
                throw DomainValidationException(
                    "Cron expression '$raw' must have exactly 5 fields: <minute> <hour> <day-of-month> <month> <day-of-week>."
                )
            }

            val minutes = parseField(parts[0], 0, 59, "minute")
            val hours = parseField(parts[1], 0, 23, "hour")
            val dom = parseField(parts[2], 1, 31, "day-of-month")
            val months = parseField(parts[3], 1, 12, "month")
            val dowRaw = parseField(parts[4], 0, 7, "day-of-week")
            val dow = dowRaw.map { if (it == 7) 0 else it }.toSet()

            return FiveField(
                raw = raw,
                minutes = minutes,
                hours = hours,
                daysOfMonth = dom,
                months = months,
                daysOfWeek = dow,
                domWildcard = parts[2] == "*",
                dowWildcard = parts[4] == "*"
            )
        }

        private fun parseField(field: String, min: Int, max: Int, name: String): Set<Int> {
            val result = mutableSetOf<Int>()
            for (segment in field.split(",")) {
                val part = segment.trim()
                if (part.isEmpty()) {
                    throw DomainValidationException("Empty segment in cron $name field '$field'.")
                }
                val stepSplit = part.split("/")
                if (stepSplit.size > 2) {
                    throw DomainValidationException("Invalid step syntax '$part' in cron $name field.")
                }
                val step = if (stepSplit.size == 2) {
                    stepSplit[1].toIntOrNull()?.takeIf { it > 0 }
                        ?: throw DomainValidationException("Invalid step value '${stepSplit[1]}' in cron $name field.")
                } else {
                    1
                }

                val rangePart = stepSplit[0]
                val (start, end) = when {
                    rangePart == "*" -> min to max
                    rangePart.contains("-") -> {
                        val bounds = rangePart.split("-")
                        if (bounds.size != 2) {
                            throw DomainValidationException("Invalid range '$rangePart' in cron $name field.")
                        }
                        val s = bounds[0].toIntOrNull()
                            ?: throw DomainValidationException("Invalid start '${bounds[0]}' in cron $name field.")
                        val e = bounds[1].toIntOrNull()
                            ?: throw DomainValidationException("Invalid end '${bounds[1]}' in cron $name field.")
                        if (s < min || e > max || s > e) {
                            throw DomainValidationException("Range $s-$e out of bounds ($min..$max) in cron $name field.")
                        }
                        s to e
                    }
                    else -> {
                        val v = rangePart.toIntOrNull()
                            ?: throw DomainValidationException("Invalid value '$rangePart' in cron $name field.")
                        if (v < min || v > max) {
                            throw DomainValidationException("Value $v out of bounds ($min..$max) in cron $name field.")
                        }
                        if (stepSplit.size == 2) v to max else v to v
                    }
                }

                var current = start
                while (current <= end) {
                    result.add(current)
                    current += step
                }
            }
            if (result.isEmpty()) {
                throw DomainValidationException("Cron $name field '$field' matched no values.")
            }
            return result
        }
    }
}
