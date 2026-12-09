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

/** Merges tagged calendar reports over local reports with the same start date. */
internal fun mergeInjuryReports(
    local: List<InjuryReport>,
    calendar: List<InjuryReport>,
): List<InjuryReport> = local.filterNot { report -> calendar.any { it.startDate == report.startDate } } + calendar

/** Tagged injury events are shared reports; their marker, not availability or event end, determines resolution. */
internal fun calendarInjuryReports(spans: List<CalendarSpan>): List<InjuryReport> =
    spans.filter { it.injuryReportEvent }.map {
        InjuryReport(
            it.first,
            it.name,
            it.injuryResolvedOn,
            fromCalendar = true,
            calendarEventId = it.eventId,
        )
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
