package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** Wellness `injury` at or above this, on intervals.icu's 1–4 scale, counts as a niggle worth reporting. */
const val INJURY_NIGGLE_THRESHOLD = 2.0

/**
 * An injury the athlete reported in the app, or a SICK or INJURED span of their calendar when [fromCalendar]; it stays
 * active until [resolvedOn] is set (AC 68).
 */
data class InjuryReport(
    val startDate: LocalDate,
    val note: String,
    val resolvedOn: LocalDate?,
    val fromCalendar: Boolean = false,
    /** The source calendar event when this report was derived from a span. */
    val calendarEventId: Long? = null,
) {
    val active: Boolean get() = resolvedOn == null
}

/** A plan workout the athlete has completed on [date]. */
data class CompletedWorkout(
    val workoutId: Long,
    val date: LocalDate,
)

/** Whether a report or restrictive injured span overlaps the weeks up to and including today. */
internal fun recentInjury(
    reports: List<InjuryReport>,
    spans: List<CalendarSpan>,
    today: LocalDate,
    weeks: Int,
): Boolean {
    val from = today.minus(weeks, DateTimeUnit.WEEK)
    val injuries =
        reports.map { it.startDate to (it.resolvedOn ?: today) } +
            spans
                .filter { it.injuryReportEvent || it.kind == SpanKind.INJURED && it.restricts }
                .map {
                    it.first to
                        (if (it.activeInjuryReport) today else it.injuryResolvedOn ?: it.last).coerceAtMost(today)
                }
    return injuries.any { (first, last) -> first <= today && last >= from }
}
