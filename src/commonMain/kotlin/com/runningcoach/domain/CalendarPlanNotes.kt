package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** Calendar-related plan notices shared by the desktop and browser. */
internal object CalendarPlanNotes {
    fun raceDayInside(span: CalendarSpan): String =
        "Race day is inside ${span.noteName} (${formatEnglishDayMonth(span.first)} – ${formatEnglishDayMonth(span.last)}); " +
            "the race stays on race day."

    fun raceDayNote(
        spans: List<CalendarSpan>,
        raceDate: LocalDate,
    ): String? =
        EventSpans
            .covering(spans, raceDate)
            .firstOrNull { it.effectiveAvailability == Availability.UNAVAILABLE }
            ?.let(::raceDayInside)

    fun handOff(lastRecoveryDay: LocalDate): String =
        "Your recovery runs to ${formatEnglishDayMonth(lastRecoveryDay)}. Continue with a new plan from then."
}
