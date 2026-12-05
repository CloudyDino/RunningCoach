package com.runningcoach.domain

import java.time.LocalDate

/**
 * A move's violation the user accepted with their [reason] (move SPEC AC 110): stored for the plan slot [workoutId]
 * holding the moved session, on its [date] when accepted, with the violation's [label] and, for a rule-table violation,
 * its week's Monday. It applies while that workout is on [date] (AC 126).
 */
data class AcceptedDeviation(
    val workoutId: Long,
    val date: LocalDate,
    val label: String,
    val weekMonday: LocalDate?,
    val reason: String,
)

/**
 * What a revision keeps of a plan's live accepted deviations (move SPEC AC 147–152): each [carried] one with the index,
 * in the revised workouts, of the one holding its unchanged session; each [dropped] one, whose session the revision
 * changes or leaves out.
 */
data class DeviationCarry(
    val carried: List<IndexedValue<AcceptedDeviation>>,
    val dropped: List<AcceptedDeviation>,
)

object PlanDeviations {
    /** The most characters a deviation's reason holds (move SPEC AC 66). */
    const val MAX_REASON_LENGTH = 200

    /** [reason] as it is stored: trimmed, and at most [MAX_REASON_LENGTH] characters. */
    fun storedReason(reason: String): String = reason.trim().take(MAX_REASON_LENGTH)

    /** A revision preview's line for [deviation], which it drops (move SPEC AC 150–152). */
    fun droppedNote(deviation: AcceptedDeviation): String = "Dropped accepted deviation: ${deviation.label} — ${deviation.reason}"

    /** A move preview's line for [deviation], which lapses as its session moves to another date (move SPEC AC 126). */
    fun lapsedNote(deviation: AcceptedDeviation): String =
        "Accepted deviation \"${deviation.label} — ${deviation.reason}\" no longer applies on the new date"

    /** Those of [deviations] whose workout is still on the date stored for it in [plan]; the rest have lapsed (AC 126). */
    fun live(
        deviations: List<AcceptedDeviation>,
        plan: AnalysedPlan,
    ): List<AcceptedDeviation> {
        val dates = plan.workouts.associate { it.workout.id to it.date }
        return deviations.filter { dates[it.workoutId] == it.date }
    }

    /**
     * [plan]'s live [deviations] through a revision to [revised]: a deviation goes with its session when a revised workout
     * holds it unchanged, on the same date with the same name and description, whose steps, classification and volume
     * follow from them; a new workout id alone changes nothing (AC 147–149). Every other live one is dropped (AC 150–152).
     */
    fun carry(
        deviations: List<AcceptedDeviation>,
        plan: AnalysedPlan,
        revised: List<FolderWorkout>,
    ): DeviationCarry {
        val sessions = plan.workouts.associateBy { it.workout.id }
        // Each revised workout holds at most one replaced workout's session.
        val claimed = mutableMapOf<Long, Int?>()
        val taken = mutableSetOf<Int>()
        val held = { workoutId: Long ->
            claimed.getOrPut(workoutId) {
                val session = sessions.getValue(workoutId)
                revised.indices
                    .firstOrNull { i ->
                        val w = revised[i]
                        i !in taken &&
                            w.date == session.date &&
                            w.name == session.workout.name &&
                            w.description == session.workout.description.orEmpty()
                    }?.also { taken += it }
            }
        }
        val carried = mutableListOf<IndexedValue<AcceptedDeviation>>()
        val dropped = mutableListOf<AcceptedDeviation>()
        for (d in live(deviations, plan)) {
            val index = held(d.workoutId)
            if (index == null) dropped += d else carried += IndexedValue(index, d)
        }
        return DeviationCarry(carried, dropped)
    }
}
