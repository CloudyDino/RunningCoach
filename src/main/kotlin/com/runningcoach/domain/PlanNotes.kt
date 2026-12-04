package com.runningcoach.domain

import java.time.LocalDate

/** The plan builder's non-blocking notes, each a sentence the form shows as it is. */
object PlanNotes {
    /** An UNAVAILABLE [span] covering a Race plan's race day, which stays on race day (SPEC AC 26, 27, 211). */
    fun raceDayInside(span: CalendarSpan): String =
        "Race day is inside ${span.noteName} (${span.first.format(
            DAY_MONTH,
        )} – ${span.last.format(DAY_MONTH)}); the race stays on race day."

    /** Why Post-race recovery is preselected: the applied Race plan's race on [raceDate] has passed (SPEC AC 129). */
    fun racePassed(raceDate: LocalDate): String = "Your race on ${raceDate.format(DAY_MONTH)} has passed"
}
