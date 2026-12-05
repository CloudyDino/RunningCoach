package com.runningcoach.domain

import java.time.LocalDate

/** The plan builder's non-blocking notes, each shown as it is. */
object PlanNotes {
    /** An UNAVAILABLE [span] covering a Race plan's race day, which stays on race day (SPEC AC 26, 27, 211). */
    fun raceDayInside(span: CalendarSpan): String =
        "Race day is inside ${span.noteName} (${span.first.format(
            DAY_MONTH,
        )} – ${span.last.format(DAY_MONTH)}); the race stays on race day."

    /**
     * The race-day note for a Race plan racing on [raceDate]: [raceDayInside] the first UNAVAILABLE span of [spans]
     * covering it, the plan builder's and the Realign card's (SPEC AC 211, 230); null when none does.
     */
    fun raceDayNote(
        spans: List<CalendarSpan>,
        raceDate: LocalDate,
    ): String? =
        EventSpans
            .covering(spans, raceDate)
            .firstOrNull { it.effectiveAvailability == Availability.UNAVAILABLE }
            ?.let(::raceDayInside)

    /** The hand-off notice after a recovery whose last day is [lastRecoveryDay] (SPEC AC 130). */
    fun handOff(lastRecoveryDay: LocalDate): String =
        "Your recovery runs to ${lastRecoveryDay.format(DAY_MONTH)}. Continue with a new plan from then."
}
