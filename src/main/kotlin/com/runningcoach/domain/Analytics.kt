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
            .maxOfOrNull {
                when (unit) {
                    VolumeUnit.DISTANCE_M -> it.distanceM
                    VolumeUnit.TIME_SEC -> it.movingTimeSec.toDouble()
                }
            } ?: 0.0
    }

    private fun monday(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
}
