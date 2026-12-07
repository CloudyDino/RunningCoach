package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** One generated workout; [day] is its offset from the folder start and [volume] is in the method's unit. */
data class PlannedWorkout(
    val day: Int,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val steps: List<StepNode>,
    val name: String,
    val description: String,
    val volume: Double,
)
