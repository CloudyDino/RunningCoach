package com.runningcoach.domain

import java.time.LocalDate

/** The plan builder's sentences: its non-blocking notes and the help lines of the fields it prefills, each shown as it is. */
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

    /** Why Post-race recovery is preselected: the applied Race plan's race on [raceDate] has passed (SPEC AC 129). */
    fun racePassed(raceDate: LocalDate): String = "Your race on ${raceDate.format(DAY_MONTH)} has passed"

    /** The hand-off notice after a recovery whose last day is [lastRecoveryDay] (SPEC AC 130). */
    fun handOff(lastRecoveryDay: LocalDate): String =
        "Your recovery runs to ${lastRecoveryDay.format(DAY_MONTH)}. Continue with a new plan from then."

    /**
     * The prefilled goal's help line (SPEC AC 167, 170, 217): predicted from [vdot], the anchor [anchorName] run on
     * [anchorDate], plus the [gain] in VDOT expected over [fullWeeks] full weeks when there is one, less [weeksAway]
     * full weeks away when there are any.
     */
    fun goalHelp(
        vdot: Double,
        anchorName: String,
        anchorDate: LocalDate,
        fullWeeks: Int?,
        gain: Int,
        weeksAway: Int,
    ): String =
        "Predicted from VDOT ${formatOneDecimal(vdot)} ($anchorName, ${anchorDate.format(DAY_MONTH)})" +
            (if (gain > 0) " + expected gain over $fullWeeks weeks (+$gain VDOT)" else "") +
            (if (weeksAway > 0) " − ${countOf(weeksAway.toLong(), "week")} away (+$weeksAway%)" else "")

    /** [n] [unit]s, or `1 [unit]`. */
    fun countOf(
        n: Long,
        unit: String,
    ): String = if (n == 1L) "1 $unit" else "$n ${unit}s"
}
