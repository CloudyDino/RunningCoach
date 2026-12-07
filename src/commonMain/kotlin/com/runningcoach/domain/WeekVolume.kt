package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** One Monday–Sunday week of running volume. */
data class WeekVolume(
    val weekStart: LocalDate,
    val distanceM: Double,
    val movingTimeSec: Long,
    val runCount: Int,
) {
    /** The week's volume in [unit]: its distance or its moving time. */
    fun volume(unit: VolumeUnit): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> distanceM
            VolumeUnit.TIME_SEC -> movingTimeSec.toDouble()
        }
}

/** Whether [activity] adds to weekly volume: a running type with a positive distance. */
internal fun countsForVolume(activity: RunActivity): Boolean = activity.type in RUN_TYPES && (activity.distanceM ?: 0.0) > 0

/** Volume of each week from [from]'s Monday through [to]'s Monday, oldest first; a week without runs is zero. */
internal fun weeklyVolumes(
    activities: List<RunActivity>,
    from: LocalDate,
    to: LocalDate,
): List<WeekVolume> {
    val byWeek = activities.filter(::countsForVolume).groupBy { mondayOnOrBefore(it.startDateLocal.date) }
    return generateSequence(mondayOnOrBefore(from)) { it.plus(1, DateTimeUnit.WEEK) }
        .takeWhile { it <= mondayOnOrBefore(to) }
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
