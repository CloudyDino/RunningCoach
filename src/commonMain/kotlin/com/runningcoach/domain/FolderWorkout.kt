package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** A workout to write to a plan folder, including its date and offset from the folder's start. */
data class FolderWorkout(
    val day: Int,
    val date: LocalDate,
    val name: String,
    val description: String,
)

/** This plan's workouts as a folder holds them, in its order; one without text holds an empty one. */
fun AnalysedPlan.folderWorkouts(): List<FolderWorkout> =
    workouts.map { FolderWorkout(it.workout.day, it.date, it.workout.name, it.workout.description.orEmpty()) }

/** Applies reviewed operations only to workouts strictly after the protected date. */
internal fun revisionWorkouts(
    dated: List<Pair<PlanWorkout, LocalDate>>,
    ops: List<RevisionOp>,
    after: LocalDate,
    folderStart: LocalDate,
): List<FolderWorkout> {
    val byId = ops.associateBy { it.workoutId }
    return dated
        .filter { (_, date) -> date > after }
        .sortedBy { (_, date) -> date }
        .mapNotNull { (workout, date) ->
            val day = daysBetweenLong(folderStart, date).toInt()
            when (val op = byId[workout.id]) {
                null -> FolderWorkout(day, date, workout.name, workout.description.orEmpty())
                is RevisionOp.Remove -> null
                is RevisionOp.Replace -> FolderWorkout(day, date, op.name, op.description)
            }
        }
}
