package com.runningcoach.domain

import kotlinx.datetime.LocalDate

internal data class RevisionWorkout(
    val day: Int,
    val date: LocalDate,
    val name: String,
    val description: String,
)

/** Applies reviewed operations only to workouts strictly after the protected date. */
internal fun revisionWorkouts(
    dated: List<Pair<PlanWorkout, LocalDate>>,
    ops: List<RevisionOp>,
    after: LocalDate,
    folderStart: LocalDate,
): List<RevisionWorkout> {
    val byId = ops.associateBy { it.workoutId }
    return dated
        .filter { (_, date) -> date > after }
        .sortedBy { (_, date) -> date }
        .mapNotNull { (workout, date) ->
            val day = daysBetweenLong(folderStart, date).toInt()
            when (val op = byId[workout.id]) {
                null -> RevisionWorkout(day, date, workout.name, workout.description.orEmpty())
                is RevisionOp.Remove -> null
                is RevisionOp.Replace -> RevisionWorkout(day, date, op.name, op.description)
            }
        }
}
