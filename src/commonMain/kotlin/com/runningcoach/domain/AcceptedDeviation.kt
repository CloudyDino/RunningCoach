package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * A move's violation the user accepted with their [reason] (move SPEC AC 110): stored for the plan slot [workoutId]
 * holding the moved session, on its [date] when accepted, with the violation's [label] and, for a rule-table violation,
 * its week's Monday and the [targets] its rule targets, each on its date then (empty: the moved session itself). It
 * applies while every workout it involves ([involved]) is on its stored date (AC 126).
 */
data class AcceptedDeviation(
    val workoutId: Long,
    val date: LocalDate,
    val label: String,
    val weekMonday: LocalDate?,
    val reason: String,
    val targets: Map<Long, LocalDate> = emptyMap(),
) {
    /** Each workout the deviation involves, the moved session's slot and the rule's targets, with its stored date. */
    val involved: Map<Long, LocalDate> get() = targets + (workoutId to date)

    /** The workouts whose findings the deviation answers for: the rule's [targets], else the moved session's slot. */
    val covered: Set<Long> get() = targets.keys.ifEmpty { setOf(workoutId) }
}

/** Whether accepted deviations still apply to the currently dated plan workouts. */
object AcceptedDeviations {
    fun live(
        deviations: List<AcceptedDeviation>,
        dates: Map<Long, LocalDate>,
    ): List<AcceptedDeviation> = deviations.filter { d -> d.involved.all { (id, date) -> dates[id] == date } }
}
