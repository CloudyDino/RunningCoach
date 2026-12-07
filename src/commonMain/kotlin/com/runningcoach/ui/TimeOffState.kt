package com.runningcoach.ui

import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SpanKind
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/** What a Settings "Time off and injuries" row is, and what its Edit and Delete act on (availability SPEC AC 59–72). */
sealed interface TimeOffEntry {
    /** A sick, injured or holiday event on the athlete's intervals.icu calendar. */
    data class Event(
        val span: CalendarSpan,
    ) : TimeOffEntry

    /** An away period kept in the app. */
    data class Away(
        val row: AwayPeriodRow,
    ) : TimeOffEntry

    /**
     * An injury report kept in the app, [report], at [index] in the stored list as read: an edit or delete touches one
     * record equal to it, the one at [index] while it still is, so never another report (SEC-4).
     */
    data class Report(
        val index: Int,
        val report: InjuryReportRecord,
    ) : TimeOffEntry
}

/**
 * One row of the list: its [type], first day [first], [dates], [source], [status] (an availability, or whether an
 * injury report is open) and [note], for [entry] (AC 61, 62).
 */
data class TimeOffRow(
    val type: String,
    val first: LocalDate,
    val last: LocalDate?,
    val dates: String,
    val source: String,
    val status: String,
    val note: String?,
    val entry: TimeOffEntry,
)

/** The injury report at [index] being edited: its [start], [note] and [resolvedOn] date, null while it is open (AC 70). */
data class InjuryReportDraft(
    val index: Int,
    val start: LocalDate,
    val note: String,
    val resolvedOn: LocalDate?,
)

/**
 * The selected athlete's span [events] from intervals.icu, or [eventsError] when they could not be read (AC 74), their
 * injury [reports], or [reportsError] when the preferences could not be read (COR-6), calendar [today], and the open
 * injury report form ([report], [fieldErrors]) or delete confirmation of an app entry ([removal]); what the last change
 * of an app entry said when it failed ([error]), and the list's line once a span event changed was gone or its deletion
 * was not read back ([notice], AC 41, COR-1).
 */
data class TimeOffState(
    val events: List<CalendarSpan> = emptyList(),
    val eventsError: String? = null,
    val reports: List<InjuryReportRecord> = emptyList(),
    val reportsError: String? = null,
    val today: LocalDate? = null,
    val report: InjuryReportDraft? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val removal: TimeOffRow? = null,
    val error: String? = null,
    val notice: String? = null,
    val showOlder: Boolean = false,
)

/** Rows grouped by whether they are current, recently ended, or older. */
data class TimeOffGroups(
    val current: List<TimeOffRow>,
    val recent: List<TimeOffRow>,
    val older: List<TimeOffRow>,
)

internal val InjuryReportRecord.start: LocalDate get() = LocalDate.parse(startDate)

internal val InjuryReportRecord.resolved: LocalDate? get() = resolvedOn?.let(LocalDate::parse)

/** Each type's place among rows of the same first day (AC 60). */
private val TYPE_ORDER = listOf(SpanKind.INJURED, SpanKind.SICK, SpanKind.HOLIDAY, SpanKind.AWAY).map { it.displayName } + INJURY_REPORT

private const val INJURY_REPORT = "Injury report"
private const val FROM_INTERVALS = "intervals.icu"
private const val FROM_APP = "This app"

/**
 * The list's rows of span [events], away periods [away] and injury [reports]: latest first day first (a report's start),
 * and on the same day Injured, Sick, Holiday, Away, then Injury report (AC 59–62).
 */
internal fun timeOffRows(
    events: List<CalendarSpan>,
    away: List<AwayPeriodRow>,
    reports: List<InjuryReportRecord>,
): List<TimeOffRow> {
    val eventRows =
        events.map { span ->
            val status = span.effectiveAvailability.label(span.capSec, separator = " · ")
            TimeOffRow(
                span.kind.displayName,
                span.first,
                span.last,
                awayPeriodDates(span),
                FROM_INTERVALS,
                status,
                span.noteText,
                TimeOffEntry.Event(span),
            )
        }
    val awayRows =
        away.map { row ->
            TimeOffRow(
                SpanKind.AWAY.displayName,
                row.span.first,
                row.span.last,
                row.dates,
                FROM_APP,
                row.label,
                row.span.noteText,
                TimeOffEntry.Away(row),
            )
        }
    val reportRows =
        reports.mapIndexed { i, report ->
            val start = report.start.format(Dates.weekdayDayMonthYear)
            val resolved = report.resolved
            val dates = resolved?.let { "$start – ${it.format(Dates.weekdayDayMonthYear)}" } ?: "Since $start"
            val status = resolved?.let { "Resolved ${it.format(Dates.weekdayDayMonthYear)}" } ?: "Open"
            TimeOffRow(
                INJURY_REPORT,
                report.start,
                resolved,
                dates,
                FROM_APP,
                status,
                report.note.trim().ifEmpty { null },
                TimeOffEntry.Report(i, report),
            )
        }
    return (eventRows + awayRows + reportRows).sortedWith(
        compareByDescending<TimeOffRow> { it.first }.thenBy { TYPE_ORDER.indexOf(it.type) },
    )
}

internal fun timeOffGroups(
    rows: List<TimeOffRow>,
    today: LocalDate,
    recentDays: Long,
): TimeOffGroups {
    val recentFrom = today.minusDays(recentDays)
    val byGroup =
        rows.groupBy { row ->
            val last = row.last
            when {
                last == null || last >= today -> 0
                last >= recentFrom -> 1
                else -> 2
            }
        }
    return TimeOffGroups(byGroup[0].orEmpty(), byGroup[1].orEmpty(), byGroup[2].orEmpty())
}

/** The span's note as a row shows it, null when blank. */
private val CalendarSpan.noteText: String? get() = note?.trim()?.takeIf { it.isNotEmpty() }
