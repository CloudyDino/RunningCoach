package com.runningcoach.domain

import kotlin.math.abs

/** Whether [other], not [placed] itself, is a long run or session the day before or after [placed]. */
internal fun hardDaysNextTo(
    placed: ClassifiedWorkout,
    other: ClassifiedWorkout,
): Boolean = other !== placed && HardDays.isHard(other.kind) && abs(daysBetweenLong(placed.date, other.date)) == 1L
