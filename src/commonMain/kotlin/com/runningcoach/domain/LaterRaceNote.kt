package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/**
 * A race plan's non-blocking note that a return from time away runs into its peak and taper (SPEC AC 46), naming
 * [earliestRaceDate], the first race date on the race's weekday whose peak week starts after the return (AC 47).
 */
data class LaterRaceNote(
    val earliestRaceDate: LocalDate,
) {
    fun message(): String =
        "Your return from time away runs into the peak and taper; consider a later race, on or after " +
            "${formatEnglishWeekdayDate(earliestRaceDate)}."

    companion object {
        /**
         * The note for a Race plan racing on [raceDate], whose peak week, the one before its taper weeks, is
         * [peakWeeksBeforeRace] weeks before race week (SPEC AC 53), when any of [windows] overlaps that week, a taper week
         * or race week (AC 46): an Away card's (AC 77).
         */
        fun forRace(
            raceDate: LocalDate,
            peakWeeksBeforeRace: Int,
            windows: List<ReturnWindow>,
        ): LaterRaceNote? = forPeak(raceDate, mondayOnOrBefore(raceDate).minus(peakWeeksBeforeRace, DateTimeUnit.WEEK), windows)

        internal fun forPeak(
            raceDate: LocalDate,
            peakMonday: LocalDate,
            windows: List<ReturnWindow>,
        ): LaterRaceNote? {
            val date = laterRaceDate(raceDate, peakMonday, windows) ?: return null
            return LaterRaceNote(date)
        }
    }
}
