package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.isoDayNumber

/**
 * How a race plan tapers into its race, as its method gives it for the race distance ([TrainingMethod.taperShape]):
 * [weekShares] are the weeks between the peak week and race week, in order, each at most its share of the peak week's
 * volume; [raceWeek] is what race week runs before the race, and race week, its race counted, is at most [raceWeekShare]
 * of the peak, so its runs before the race take what the race leaves of that share, shakeouts at the method minimum when
 * it leaves none; a Copeland race week ([RaceWeekShape.easyCuts]) takes its own normal week less its cuts instead
 * ([MethodPlanBuilder.raceWeekBudget]). The peak is [weeks] + 1 weeks before race week.
 */
data class TaperShape(
    val weekShares: List<Double>,
    val raceWeekShare: Double,
    val raceWeek: RaceWeekShape = RaceWeekShape.EASY,
) {
    /** The taper weeks before race week. */
    val weeks: Int get() = weekShares.size

    /**
     * This shape for a race on [raceDay] whose taper windows reach [windowDays] days before it
     * ([HardDays.longRunWindow]). A shape tapering in race week alone gains the week before race week
     * when the windows reach back into it, as they do for a race early in its week: that week, held a unit under the
     * peak, is the one they cut, so the peak stays whole.
     */
    fun forRaceOn(
        raceDay: DayOfWeek,
        windowDays: Long,
    ): TaperShape = if (weeks == 0 && raceDay.isoDayNumber < windowDays) copy(weekShares = listOf(WINDOWS_ONLY_SHARE)) else this

    companion object {
        // The week only the race's taper windows cut: at the peak, which a taper week stays a unit under.
        private const val WINDOWS_ONLY_SHARE = 1.0

        /**
         * The taper weeks before race week of every race plan written before tapers followed the race distance, which a
         * plan record without its own reads as, so its peak stays 3 weeks out.
         */
        const val LEGACY_WEEKS = 2
    }
}

/**
 * Race week's runs before the race, as a method plans them for a race distance (docs/DOMAIN.md "Taper by race
 * distance"). [sessions] of the week's own quality sessions stay, each on a run day at least the method's quality window
 * before the race and nearest it ([TrainingMethod.qualityMinDaysBeforeRace]), none the day after another; null keeps
 * every session of the schedule's week but the one the race replaces. A [sharpener] comes first, 2-3 days out, and
 * counts among the week's sessions. [easyCuts] null shares the rest of race week's budget out as easy running
 * ([TaperShape.raceWeekShare]); otherwise race week is a Copeland week: every easy run is as long as the peak week's
 * normal easy run, the last ones before the race shortened by these shares, nearest the race first, none longer, within
 * the normal week less those cuts, its race not counted, and shares that budget as for null when it does not fit.
 * [longRunDaysBefore] set keeps the normal week's long run, as built for it, on its day when that is at least so many
 * days before the race (Copeland's 5K week, ch. 4); null, or a day nearer the race or after it, drops it.
 */
data class RaceWeekShape(
    val sessions: Int? = 0,
    val sharpener: Sharpener? = null,
    val easyCuts: List<Double>? = null,
    val longRunDaysBefore: Int? = null,
) {
    companion object {
        /** Easy runs only, sharing race week's budget. */
        val EASY = RaceWeekShape()
    }
}

/**
 * A race-week sharpener (Copeland, The Norwegian Singles Method, Tables 3.3 and 3.5): [reps] reps of [repSec] with
 * [walkSec] walks, at the method's band for the race pace of [repPaceDistanceM], the last [goalPaceReps] of them at the
 * goal race's pace, on the run day [daysBefore] the race, the furthest first.
 */
data class Sharpener(
    val reps: Int,
    val repSec: Int,
    val walkSec: Int,
    val repPaceDistanceM: Double,
    val goalPaceReps: Int,
    val daysBefore: IntRange,
)
