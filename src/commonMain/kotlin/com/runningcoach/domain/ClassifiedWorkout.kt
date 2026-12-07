package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * A dated workout with its kind and per-zone volume. [volume] is in the plan method's unit; [zoneDistanceM] and
 * [zoneTimeSec] hold only the zones the workout has leaves in.
 */
data class ClassifiedWorkout(
    val workout: PlanWorkout,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val zoneDistanceM: Map<Zone, Double>,
    val zoneTimeSec: Map<Zone, Double>,
    val volume: Double,
    val hasHillSprints: Boolean,
    val hasStrides: Boolean,
    val fullyEncodable: Boolean,
)
