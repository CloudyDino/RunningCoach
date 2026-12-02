package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** One Monday–Sunday week of running volume. */
data class WeekVolume(
    val weekStart: LocalDate,
    val distanceM: Double,
    val movingTimeSec: Long,
    val runCount: Int,
)

/** One wellness field's values by date, oldest first. */
data class WellnessSeries(
    val field: String,
    val points: List<Pair<LocalDate, Double>>,
)

/** Dashboard figures computed from activities and wellness records. */
object Analytics {
    private const val CURRENT_VOLUME_WEEKS = 4L
    private const val DAYS_PER_WEEK = 7L

    /** Whether [a] adds to weekly volume: a running type with a positive distance (AC 1, 2). */
    fun countsForVolume(a: RunActivity): Boolean = a.type in RUN_TYPES && (a.distanceM ?: 0.0) > 0

    /** Volume of each week from [from]'s Monday through [to]'s Monday, oldest first; a week without runs is zero. */
    fun weeklyVolumes(
        activities: List<RunActivity>,
        from: LocalDate,
        to: LocalDate,
    ): List<WeekVolume> {
        val byWeek = activities.filter(::countsForVolume).groupBy { monday(it.startDateLocal.toLocalDate()) }
        return generateSequence(monday(from)) { it.plusWeeks(1) }
            .takeWhile { it <= monday(to) }
            .map { weekStart ->
                val runs = byWeek[weekStart].orEmpty()
                WeekVolume(
                    weekStart = weekStart,
                    distanceM = runs.sumOf { it.distanceM ?: 0.0 },
                    movingTimeSec = runs.sumOf { (it.movingTimeSec ?: 0).toLong() },
                    runCount = runs.size,
                )
            }.toList()
    }

    /** One series per field present in any of [records], sorted by field name (AC 3). */
    fun wellnessSeries(records: List<WellnessRecord>): List<WellnessSeries> {
        val sorted = records.sortedBy { it.date }
        return sorted
            .flatMap { it.values.keys }
            .toSortedSet()
            .map { field -> WellnessSeries(field, sorted.mapNotNull { r -> r.values[field]?.let { r.date to it } }) }
    }

    /**
     * The default weekly volume ceiling in [unit]: the largest of the [LOOKBACK_WEEKS] completed weeks before
     * [today]'s week, so the current partial week never counts; 0.0 when none has a run (AC 4).
     */
    fun defaultVolumeCeiling(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): Double {
        val currentWeek = monday(today)
        return weeklyVolumes(activities, currentWeek.minusWeeks(LOOKBACK_WEEKS.toLong()), currentWeek.minusWeeks(1))
            .maxOfOrNull { it.volume(unit) } ?: 0.0
    }

    /**
     * Current weekly volume in [unit]: the mean of the [CURRENT_VOLUME_WEEKS] completed weeks before [today]'s week. A
     * zero week overlapping any of [spans] or a report's `startDate` through `resolvedOn` (or [today] while open) is
     * left out (AC 40); any other zero week counts (AC 41). Null when those weeks hold no run (AC 42) or all are left out.
     */
    fun currentVolume(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
        spans: List<CalendarSpan>,
        reports: List<InjuryReport>,
    ): Double? {
        val currentWeek = monday(today)
        val weeks = weeklyVolumes(activities, currentWeek.minusWeeks(CURRENT_VOLUME_WEEKS), currentWeek.minusWeeks(1))
        if (weeks.none { it.runCount > 0 }) return null
        val absences = spans.map { it.first to it.last } + reports.map { it.startDate to (it.resolvedOn ?: today) }
        return weeks
            .filterNot { week ->
                val weekEnd = week.weekStart.plusDays(DAYS_PER_WEEK - 1)
                week.volume(unit) == 0.0 && absences.any { (first, last) -> first <= weekEnd && last >= week.weekStart }
            }.map { it.volume(unit) }
            .takeIf { it.isNotEmpty() }
            ?.average()
    }

    private fun WeekVolume.volume(unit: VolumeUnit): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> distanceM
            VolumeUnit.TIME_SEC -> movingTimeSec.toDouble()
        }

    private fun monday(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
}
