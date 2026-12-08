package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** One workout changed by a week card, with the exact before and after shown to the athlete. */
data class WeekEdit(
    val workoutId: Long,
    val date: LocalDate,
    val kind: WorkoutKind,
    val before: WorkoutSnapshot,
    val after: WorkoutSnapshot,
    val cut: Double,
    val volumeAfter: Double,
    val volumeUnit: VolumeUnit,
    val writable: Boolean,
    val shownCut: Double = cut,
)
