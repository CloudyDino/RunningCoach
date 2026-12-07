package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.math.roundToInt

/** How the athlete has been running: weekly frequency, usual run days and usual long-run day. */
data class RunPattern(
    val runsPerWeek: Int,
    val runDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
)

internal val PLAN_RUNS_PER_WEEK = 3..7
internal const val RUN_PATTERN_WEEKS = 8L
private const val RUN_PATTERN_MIN_WEEKS = 3
private const val RUN_DAY_SHARE = 0.25

/** Infers a weekly running pattern from completed, unrestricted weeks. */
internal fun recentRunPattern(
    activities: List<RunActivity>,
    today: LocalDate,
    spans: List<CalendarSpan>,
): RunPattern? {
    val currentWeek = mondayOnOrBefore(today)
    val from = currentWeek.minus(RUN_PATTERN_WEEKS.toInt(), DateTimeUnit.WEEK)
    val days =
        activities
            .filter(::countsForVolume)
            .groupBy { it.startDateLocal.date }
            .filterKeys { it >= from && it < currentWeek }
            .mapValues { (_, runs) -> runs.maxOf { it.distanceM ?: 0.0 } }
    val weeks =
        days.entries
            .groupBy { mondayOnOrBefore(it.key) }
            .filterKeys { week -> !VolumeHistory.restricted(spans, week) }
            .values
    if (weeks.size < RUN_PATTERN_MIN_WEEKS) return null
    val counts = weeks.map { it.size }.sorted()
    val median = (counts[(counts.size - 1) / 2] + counts[counts.size / 2]) / 2.0
    val runsPerWeek = median.roundToInt().coerceIn(PLAN_RUNS_PER_WEEK)
    val longRuns = weeks.map { week -> week.maxWith(compareBy({ it.value }, { it.key })).key }
    val longRunDay = longRuns.groupBy { it.dayOfWeek }.maxWith(compareBy({ it.value.size }, { it.value.max() })).key
    val weeksRunOn = weeks.flatMap { week -> week.map { it.key.dayOfWeek } }.groupingBy { it }.eachCount()
    val usual = DayOfWeek.entries.filter { (weeksRunOn[it] ?: 0) >= RUN_DAY_SHARE * weeks.size }.toSet() + longRunDay
    val topUp = DayOfWeek.entries.filter { it !in usual }.sortedByDescending { weeksRunOn[it] ?: 0 }
    return RunPattern(runsPerWeek, usual + topUp.take((runsPerWeek - usual.size).coerceAtLeast(0)), longRunDay)
}
