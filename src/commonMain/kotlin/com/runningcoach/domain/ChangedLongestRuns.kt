package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** A non-race workout and its volume in the plan being revised. */
internal data class RevisionRun(
    val workoutId: Long,
    val date: LocalDate,
    val volume: Double,
)

/** Keep the largest pre-change run for each week touched by revision operations. */
internal fun withChangedLongestRuns(
    rebased: Map<Int, Double>,
    runs: List<RevisionRun>,
    ops: List<RevisionOp>,
    start: LocalDate,
): Map<Int, Double> {
    val changed = ops.mapNotNull { op -> runs.firstOrNull { it.workoutId == op.workoutId } }.map { weekIndexFrom(start, it.date) }
    val longest = changed.toSet().associateWith { i -> runs.filter { weekIndexFrom(start, it.date) == i }.maxOf { it.volume } }
    return (rebased.keys + longest.keys).associateWith { maxOf(rebased[it] ?: 0.0, longest[it] ?: 0.0) }
}
