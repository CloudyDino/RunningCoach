package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Where a long run or session may sit, as AwayRule's `fits` and MoveCheck both judge a workout placed on a day: never the
 * day before or after another one (an app default with no book source), and never inside the window before the race
 * ([longRunWindow], `TrainingMethod.qualityMinDaysBeforeRace`).
 */
internal object HardDays {
    /** Whether [kind] is a long run or session. */
    fun isHard(kind: WorkoutKind): Boolean = kind == WorkoutKind.LONG || kind == WorkoutKind.QUALITY

    /** Whether [other], not [placed] itself, is a long run or session the day before or after [placed]. */
    fun nextTo(
        placed: ClassifiedWorkout,
        other: ClassifiedWorkout,
    ): Boolean = other !== placed && isHard(other.kind) && abs(ChronoUnit.DAYS.between(placed.date, other.date)) == 1L

    /**
     * The days before the race inside which [method] places no long run: [raceWeek]'s own window when race week keeps its
     * long run (a Singles 5K's, [RaceWeekShape.longRunDaysBefore]), else the method's; the plan generator holds its long
     * runs to it too.
     */
    fun longRunWindow(
        method: TrainingMethod,
        raceWeek: RaceWeekShape?,
    ): Long = raceWeek?.longRunDaysBefore?.toLong() ?: method.longRunMinDaysBeforeRace

    /**
     * The days before the race inside which [method] places no workout of [kind], race week planned as [raceWeek]; null
     * for an easy run or the race.
     */
    fun raceWindow(
        method: TrainingMethod,
        kind: WorkoutKind,
        raceWeek: RaceWeekShape?,
    ): Long? =
        when (kind) {
            WorkoutKind.LONG -> longRunWindow(method, raceWeek)
            WorkoutKind.QUALITY -> method.qualityMinDaysBeforeRace
            WorkoutKind.EASY, WorkoutKind.RACE -> null
        }

    /** Whether a workout of [kind] on [date] is inside [method]'s window before the race on [race] ([raceWindow]). */
    fun inRaceWindow(
        method: TrainingMethod,
        kind: WorkoutKind,
        date: LocalDate,
        race: LocalDate,
        raceWeek: RaceWeekShape?,
    ): Boolean = raceWindow(method, kind, raceWeek)?.let { ChronoUnit.DAYS.between(date, race) in 0 until it } ?: false
}
