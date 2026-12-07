package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * A race plan's non-blocking note that a return from time away runs into its peak and taper (SPEC AC 46), naming
 * [earliestRaceDate], the first race date on the race's weekday whose peak week starts after the return (AC 47).
 */
data class LaterRaceNote(
    val earliestRaceDate: LocalDate,
) {
    fun message(): String =
        "Your return from time away runs into the peak and taper; consider a later race, on or after " +
            "${formatDisplayDate(earliestRaceDate)}."

    companion object {
        /** [spec]'s note when any of its return [windows] overlaps its peak week, a taper week or race week; else null. */
        fun of(
            spec: PlanSpec,
            windows: List<ReturnWindow>,
        ): LaterRaceNote? {
            // A plan without a race never shows the note (SPEC AC 49).
            val raceDate = spec.raceDate ?: return null
            return of(raceDate, spec.folderStart.toJavaLocalDate().plusWeeks(spec.peakWeekIndex.toLong()), windows)
        }

        /**
         * The note for a Race plan racing on [raceDate], whose peak week, the one before its taper weeks, is
         * [peakWeeksBeforeRace] weeks before race week (SPEC AC 53), when any of [windows] overlaps that week, a taper week
         * or race week (AC 46): an Away card's (AC 77).
         */
        fun forRace(
            raceDate: LocalDate,
            peakWeeksBeforeRace: Int,
            windows: List<ReturnWindow>,
        ): LaterRaceNote? = of(raceDate, mondayOnOrBefore(raceDate).minusWeeks(peakWeeksBeforeRace.toLong()), windows)

        private fun of(
            raceDate: LocalDate,
            peakMonday: LocalDate,
            windows: List<ReturnWindow>,
        ): LaterRaceNote? {
            val date = laterRaceDate(raceDate.toKotlinLocalDate(), peakMonday.toKotlinLocalDate(), windows) ?: return null
            return LaterRaceNote(date.toJavaLocalDate())
        }
    }
}
