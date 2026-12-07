package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** A workout as a realignment comparison reads it. */
internal data class DiffWorkout(
    val date: LocalDate,
    val title: String,
    val volume: Double,
)

/** Compare each calendar week through the last workout in either plan. */
internal fun realignDiff(
    current: List<DiffWorkout>,
    proposed: List<DiffWorkout>,
    from: LocalDate,
    formatVolume: (Double) -> String,
): List<PlanDiffLine> {
    val first = mondayOnOrBefore(from)
    val last = mondayOnOrBefore((current + proposed).maxOfOrNull { it.date } ?: first)
    val week = { workouts: List<DiffWorkout>, monday: LocalDate ->
        val inWeek = workouts.filter { mondayOnOrBefore(it.date) == monday }
        val volume = formatVolume(inWeek.sumOf { it.volume })
        if (inWeek.isEmpty()) "No workouts" else "$volume · ${inWeek.joinToString(", ") { it.title }}"
    }
    return generateSequence(first) { it.plus(1, DateTimeUnit.WEEK) }
        .takeWhile { it <= last }
        .map { PlanDiffLine(formatEnglishDayMonth(it), week(current, it), week(proposed, it)) }
        .toList()
}
