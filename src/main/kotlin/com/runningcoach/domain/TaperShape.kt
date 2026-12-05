package com.runningcoach.domain

import java.time.DayOfWeek

/**
 * How a race plan tapers into its race, as its method gives it for the race distance ([TrainingMethod.taperShape]):
 * [weekShares] are the weeks between the peak week and race week, in order, each at most its share of the peak week's
 * volume, and race week's easy running is at most [raceWeekShare] of the peak. The peak is [weeks] + 1 weeks before
 * race week.
 */
data class TaperShape(
    val weekShares: List<Double>,
    val raceWeekShare: Double,
) {
    /** The taper weeks before race week. */
    val weeks: Int get() = weekShares.size

    /**
     * This shape for a race on [raceDay] whose taper windows reach [windowDays] days before it
     * ([TrainingMethod.longRunMinDaysBeforeRace]). A shape tapering in race week alone gains the week before race week
     * when the windows reach back into it, as they do for a race early in its week: that week, held a unit under the
     * peak, is the one they cut, so the peak stays whole.
     */
    fun forRaceOn(
        raceDay: DayOfWeek,
        windowDays: Long,
    ): TaperShape = if (weeks == 0 && raceDay.value < windowDays) copy(weekShares = listOf(WINDOWS_ONLY_SHARE)) else this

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
