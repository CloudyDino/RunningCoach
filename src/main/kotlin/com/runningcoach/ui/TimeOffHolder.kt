package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.prefsIo
import com.runningcoach.app.todayFor
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.SpanKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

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
 * One row of the list: its [type], first day [first], last day [last] (null for an open injury report), [dates],
 * [source], [status] (an availability, or whether an injury report is open) and [note], for [entry] (AC 61, 62).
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
 * of an app entry said when it failed ([error]), the list's line once a span event changed was gone or its deletion
 * was not read back ([notice], AC 41, COR-1), and whether the entries that ended long ago are shown ([showOlder]).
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

/**
 * The list's rows in their groups, each in the list's order: [current] ends today or later, or is an open injury report;
 * [recent] ended within the last [TimeOffHolder.RECENT_DAYS] days; [older] ended before that, behind "Show older".
 */
data class TimeOffGroups(
    val current: List<TimeOffRow>,
    val recent: List<TimeOffRow>,
    val older: List<TimeOffRow>,
)

/**
 * Settings → Time off and injuries (availability SPEC AC 59–77): one list of the athlete's sick, injured and holiday
 * events, read from intervals.icu from [DAYS_BACK] days before today to [DAYS_AHEAD] after it, and the app's away periods
 * and injury reports, each with Edit and Delete; adding is the calendar's. Events change through [spans], away periods
 * through [away], and injury reports here. [onChanged] runs after every change for the athlete still selected, so the
 * analysis, the plan builder and the calendar follow it (AC 75).
 */
class TimeOffHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val onChanged: () -> Unit = {},
) {
    private val mutableState = MutableStateFlow(TimeOffState())
    val state: StateFlow<TimeOffState> = mutableState.asStateFlow()

    // Each source's failure is caught and shown on its own as it is read, so a load reports nothing here, and never
    // clears what the last change said (COR-1, COR-6).
    private val loads = LoadRunner(scope, session) { _, _ -> }

    /** The away periods' form and store. */
    val away = AwayPeriodsHolder(session, scope, onChanged)

    /** The editor and delete confirmation of the athlete's span events, which reads the list again after each write. */
    val spans =
        SpanEditorHolder(
            session,
            scope,
            known = {
                state.value.events +
                    away.state.value.rows
                        .map { it.span }
            },
            onResult = ::spanWritten,
        )

    /** The report write in progress; another while it runs returns it rather than writing twice. */
    private var write: Job? = null

    /** The injury report as it read when its form opened, which a save replaces (SEC-4). */
    private var reportShown: InjuryReportRecord? = null

    init {
        session.onAthleteChange(scope) {
            // The previous athlete's rows and open form never apply to the new selection.
            mutableState.value = TimeOffState()
            load()
        }
    }

    /**
     * Reads the athlete's injury reports, away periods and span events again, each on its own: events that cannot be
     * read leave the app's rows listed and say why (AC 74), and preferences that cannot be read leave the events listed
     * and say why (COR-6). The older entries collapse again.
     */
    fun load(): Job {
        mutableState.update { it.copy(showOlder = false) }
        return read()
    }

    /**
     * Shows or hides the entries that ended more than [RECENT_DAYS] days ago; hiding them closes the delete confirmation
     * of one among them, which would otherwise come back with them.
     */
    fun toggleOlder() {
        val removal = state.value.removal
        val hidesRemoval =
            state.value.showOlder &&
                removal != null &&
                removal in timeOffGroups(timeOffRows(state.value.events, away.state.value.rows, state.value.reports), today()).older
        mutableState.update {
            if (hidesRemoval) it.copy(showOlder = false, removal = null, error = null) else it.copy(showOlder = !it.showOlder)
        }
    }

    /** The athlete's today as the list last read it, or the computer's before then. */
    fun today(): LocalDate = state.value.today ?: todayFor(null, session.services.clock)

    /** [load] without collapsing the older entries, so a row just edited among them stays in view. */
    private fun read(): Job {
        away.load()
        return loads.launch {
            val athleteId = session.selectedAthleteId.value
            try {
                val reports = session.services.prefsIo("read") { it.load().settings(athleteId).injuryReports }
                if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(reports = reports, reportsError = null) }
            } catch (e: PreferencesException) {
                if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(reportsError = e.message) }
            }
            val events =
                try {
                    val today = session.today()
                    // Kept even when the events can't be read, so the list groups by the athlete's today, not the computer's.
                    if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(today = today) }
                    session.eventsOverlapping(today.minusDays(DAYS_BACK), today.plusDays(DAYS_AHEAD), athleteId)
                } catch (e: IntervalsApiException) {
                    if (athleteId == session.selectedAthleteId.value) {
                        val detail = loadErrorText(e, session)
                        mutableState.update {
                            it.copy(
                                events = emptyList(),
                                eventsError =
                                    AvailabilityService.COULD_NOT_READ +
                                        if (session.client.oauth) detail else detail.replaceFirst("intervals.icu ", "it "),
                            )
                        }
                    }
                    return@launch
                }
            if (athleteId != session.selectedAthleteId.value) return@launch
            mutableState.update { it.copy(events = EventSpans.spans(events), eventsError = null) }
        }
    }

    /** A row's Edit: the span editor, the away form or the injury report form, in place of any other open (AC 64, 65, 70). */
    fun edit(row: TimeOffRow) {
        closeAll()
        when (val entry = row.entry) {
            is TimeOffEntry.Event -> spans.openEdit(entry.span)
            is TimeOffEntry.Away -> away.startEdit(entry.row)
            is TimeOffEntry.Report -> {
                reportShown = entry.report
                mutableState.update {
                    it.copy(report = InjuryReportDraft(entry.index, entry.report.start, entry.report.note, entry.report.resolved))
                }
            }
        }
    }

    /** A row's Delete: its confirmation, in place of any other open (AC 64, 66, 72). */
    fun delete(row: TimeOffRow) {
        closeAll()
        when (val entry = row.entry) {
            is TimeOffEntry.Event -> spans.openRemoval(entry.span)
            is TimeOffEntry.Away, is TimeOffEntry.Report -> mutableState.update { it.copy(removal = row) }
        }
    }

    /** Closes every form and confirmation, sending nothing; a span write being sent goes on. */
    fun closeAll() {
        spans.cancel()
        away.cancel()
        mutableState.update { it.copy(report = null, removal = null, fieldErrors = emptyMap(), error = null, notice = null) }
    }

    /**
     * Removes the app entry the confirmation names, and only it, even beside an identical one or after another delete
     * moved it in the list (AC 66, 72, SEC-4): an away period by its stable id, an injury report as it read. The
     * confirmation stays open until the removal is stored, and says why when it is not.
     */
    fun confirmRemoval(): Job {
        val row = state.value.removal ?: return completedJob()
        return when (val entry = row.entry) {
            is TimeOffEntry.Away ->
                scope.launch {
                    away.delete(entry.row).join()
                    if (away.state.value.error == null) mutableState.update { s -> s.copy(removal = s.removal?.takeUnless { it == row }) }
                }
            is TimeOffEntry.Report -> storeReports { reports -> reports.replacing(entry.index, entry.report, null) }
            is TimeOffEntry.Event -> completedJob()
        }
    }

    fun setReportStart(date: LocalDate) = editReport { it.copy(start = date) }

    fun setReportNote(text: String) = editReport { it.copy(note = text) }

    fun setReportResolved(date: LocalDate?) = editReport { it.copy(resolvedOn = date) }

    private fun editReport(transform: (InjuryReportDraft) -> InjuryReportDraft) =
        mutableState.update { s -> s.copy(report = s.report?.let(transform)) }

    /**
     * Stores the report form's report in its own place (AC 70, 71): a start or resolved date after today, or a resolved
     * date before the start, shows a field error and stores nothing.
     */
    fun saveReport(): Job {
        val draft = state.value.report ?: return completedJob()
        val today = today()
        val resolved = draft.resolvedOn
        val errors =
            buildMap {
                if (draft.start > today) put(FIELD_START, START_AFTER_TODAY)
                when {
                    resolved == null -> Unit
                    resolved > today -> put(FIELD_RESOLVED, RESOLVED_AFTER_TODAY)
                    resolved < draft.start -> put(FIELD_RESOLVED, RESOLVED_BEFORE_START)
                }
            }
        mutableState.update { it.copy(fieldErrors = errors) }
        if (errors.isNotEmpty()) return completedJob()
        val record = InjuryReportRecord(draft.start.toString(), draft.note.trim(), resolved?.toString())
        val shown = reportShown ?: return completedJob()
        return storeReports { reports -> reports.replacing(draft.index, shown, record) }
    }

    /**
     * Writes [transform] of the athlete's stored injury reports, then lists them and closes the form and confirmation;
     * a failure, or a [transform] that finds the report changed (null), shows why and keeps them open.
     */
    private fun storeReports(transform: (List<InjuryReportRecord>) -> List<InjuryReportRecord>?): Job {
        write?.takeIf { it.isActive }?.let { return it }
        val athleteId = session.selectedAthleteId.value
        return scope
            .launch {
                var changed = false
                val saved =
                    try {
                        session.services.prefsIo("use") { store ->
                            store
                                .updateAthlete(athleteId) { s ->
                                    transform(s.injuryReports)?.let { s.copy(injuryReports = it) } ?: s.also { changed = true }
                                }.injuryReports
                        }
                    } catch (e: PreferencesException) {
                        if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(error = e.message) }
                        return@launch
                    }
                if (changed) {
                    if (athleteId ==
                        session.selectedAthleteId.value
                    ) {
                        mutableState.update { it.copy(reports = saved, error = REPORT_CHANGED) }
                    }
                    return@launch
                }
                if (athleteId == session.selectedAthleteId.value) {
                    mutableState.update { it.copy(reports = saved, report = null, removal = null, fieldErrors = emptyMap(), error = null) }
                    onChanged()
                }
            }.also { write = it }
    }

    /**
     * After a span write returned [result]: the list is read again, and the others told whenever it may have written; an
     * event gone from intervals.icu, or a deletion not read back, says so on the list, which no reload clears (AC 41, 64,
     * 75, COR-1, COR-8).
     */
    private fun spanWritten(result: SpanWriteResult) {
        val said =
            when {
                result == SpanWriteResult.Gone -> SPAN_GONE
                result is SpanWriteResult.Unconfirmed && spans.state.value.editor == null -> result.message
                else -> null
            }
        mutableState.update { it.copy(notice = said) }
        if (result !is SpanWriteResult.Changed && result !is SpanWriteResult.NotWritable && result != SpanWriteResult.Busy) read()
        if (result.mayHaveWritten) onChanged()
    }

    companion object {
        /** How far before and after today the list reads span events (availability SPEC D25). */
        const val DAYS_BACK = 365L
        const val DAYS_AHEAD = 730L

        /** How many days an entry that has ended stays listed before it goes behind "Show older". */
        const val RECENT_DAYS = 90L

        const val CURRENT_HEADING = "Current and upcoming"
        const val RECENT_HEADING = "Past $RECENT_DAYS days"

        /** The older entries' toggle, with their [count]. */
        fun olderToggle(
            count: Int,
            shown: Boolean,
        ): String = "${if (shown) "Hide" else "Show"} older ($count)"

        /** [TimeOffState.fieldErrors] keys of the injury report form. */
        const val FIELD_START = "start"
        const val FIELD_RESOLVED = "resolved"

        const val START_AFTER_TODAY = "The start can't be after today."
        const val RESOLVED_AFTER_TODAY = "The resolved date can't be after today."
        const val RESOLVED_BEFORE_START = "The resolved date is before the start."

        /** What a report's save or delete says when the report no longer reads as it did (SEC-4). */
        const val REPORT_CHANGED = "This report changed; check it and try again."

        /** The list's line saying where entries are added (AC 63). */
        const val ADD_FROM_CALENDAR = "Add from the Calendar: click a day or drag across days."
    }
}

private val InjuryReportRecord.start: LocalDate get() = LocalDate.parse(startDate)

/**
 * These reports with one record equal to [shown] replaced by [by], or removed when [by] is null: the one at [index] while
 * it still is [shown], else the first equal to it, as equal records cannot be told apart; null when none is (SEC-4).
 */
private fun List<InjuryReportRecord>.replacing(
    index: Int,
    shown: InjuryReportRecord,
    by: InjuryReportRecord?,
): List<InjuryReportRecord>? {
    val at = index.takeIf { getOrNull(it) == shown } ?: indexOf(shown).takeIf { it >= 0 } ?: return null
    return if (by == null) filterIndexed { i, _ -> i != at } else mapIndexed { i, r -> if (i == at) by else r }
}

private val InjuryReportRecord.resolved: LocalDate? get() = resolvedOn?.let(LocalDate::parse)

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
                AwayPeriodsHolder.dates(span),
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

/**
 * [rows] in their groups against [today], keeping their order: a row whose last day is today or later, or an open injury
 * report, is current; one that ended at most [TimeOffHolder.RECENT_DAYS] days ago is recent; any other is older.
 */
internal fun timeOffGroups(
    rows: List<TimeOffRow>,
    today: LocalDate,
): TimeOffGroups {
    val recentFrom = today.minusDays(TimeOffHolder.RECENT_DAYS)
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
