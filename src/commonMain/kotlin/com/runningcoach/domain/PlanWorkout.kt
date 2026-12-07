package com.runningcoach.domain

/** A workout read back from a plan folder; [day] is its offset from the folder start, [doc] null when unparsed. */
data class PlanWorkout(
    val id: Long,
    val folderId: Long,
    val day: Int,
    val name: String,
    val description: String?,
    val doc: WorkoutDoc?,
)
