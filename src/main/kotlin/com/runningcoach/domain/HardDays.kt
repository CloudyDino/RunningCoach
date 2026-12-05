package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Where a long run or session may sit, as AwayRule's `fits` and MoveCheck both judge a workout placed on a day: never the
 * day before or after another one (an app default with no book source), and never inside the method's window before the
 * race (`TrainingMethod.longRunMinDaysBeforeRace`, `qualityMinDaysBeforeRace`).
 */
internal object HardDays {
    /** Whether [kind] is a long run or session. */
    fun isHard(kind: WorkoutKind): Boolean = kind == WorkoutKind.LONG || kind == WorkoutKind.QUALITY

    /** Whether [other], not [placed] itself, is a long run or session the day before or after [placed]. */
    fun nextTo(
        placed: ClassifiedWorkout,
        other: ClassifiedWorkout,
    ): Boolean = other !== placed && isHard(other.kind) && abs(ChronoUnit.DAYS.between(placed.date, other.date)) == 1L

    /** The days before the race inside which [method] places no workout of [kind]; null for an easy run or the race. */
    fun raceWindow(
        method: TrainingMethod,
        kind: WorkoutKind,
    ): Long? =
        when (kind) {
            WorkoutKind.LONG -> method.longRunMinDaysBeforeRace
            WorkoutKind.QUALITY -> method.qualityMinDaysBeforeRace
            WorkoutKind.EASY, WorkoutKind.RACE -> null
        }

    /** Whether a workout of [kind] on [date] is inside [method]'s window before the race on [race]. */
    fun inRaceWindow(
        method: TrainingMethod,
        kind: WorkoutKind,
        date: LocalDate,
        race: LocalDate,
    ): Boolean = raceWindow(method, kind)?.let { ChronoUnit.DAYS.between(date, race) in 0 until it } ?: false
}
