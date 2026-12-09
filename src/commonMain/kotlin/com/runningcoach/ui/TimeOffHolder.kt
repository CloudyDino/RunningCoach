package com.runningcoach.ui

import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.SpanKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/**
 * Settings → Time off and injuries (availability SPEC AC 59–77): one list of the athlete's sick, injured and holiday
 * events, read from intervals.icu from [EVENTS_BACK_DAYS] before today to [DAYS_AHEAD] after it, plus marked reports
 * up to the report-history limit,
 * and injury reports, each with Edit and Delete; adding is the calendar's. Events change through [spans], away periods
 * through [away], and injury reports here. [onChanged] runs after every change for the athlete still selected, so the
 * analysis, the plan builder and the calendar follow it (AC 75).
 */
class TimeOffHolder(
    private val session: TimeOffSession,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    private val onChanged: () -> Unit = {},
) {
    private val mutableState = MutableStateFlow(TimeOffState())
    val state: StateFlow<TimeOffState> = mutableState.asStateFlow()

    // Each source's failure is caught and shown on its own as it is read, so a load reports nothing here, and never
    // clears what the last change said (COR-1, COR-6).
    private val loads = LoadRunner(scope, session::loadErrorText, log) { _, _ -> }

    /** The away periods' form and store. */
    val away = AwayPeriodsHolder(session, scope, log, onChanged)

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
                removal in
                timeOffGroups(timeOffRows(state.value.events, away.state.value.rows, state.value.reports), today(), RECENT_DAYS).older
        mutableState.update {
            if (hidesRemoval) it.copy(showOlder = false, removal = null, error = null) else it.copy(showOlder = !it.showOlder)
        }
    }

    /** The athlete's today as the list last read it, or the computer's before then. */
    fun today(): LocalDate = state.value.today ?: session.fallbackToday()

    /** [load] without collapsing the older entries, so a row just edited among them stays in view. */
    private fun read(): Job {
        away.load()
        return loads.launch {
            val athleteId = session.selectedAthleteId.value
            try {
                val reports = session.athleteSettings(athleteId).injuryReports
                if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(reports = reports, reportsError = null) }
            } catch (e: PreferencesException) {
                if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(reportsError = e.message) }
            }
            val events =
                try {
                    val today = session.today()
                    // Kept even when the events can't be read, so the list groups by the athlete's today, not the computer's.
                    if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(today = today) }
                    val ordinary = session.eventsOverlapping(today.minusDays(EVENTS_BACK_DAYS), today.plusDays(DAYS_AHEAD), athleteId)
                    val historicalIllnessEvents =
                        session
                            .injuryEvents(today.minusDays(InjuryCalendarReport.MAX_REPORT_AGE_DAYS), today, athleteId)
                            .filter { InjuryCalendarReport.isReport(it.externalId) }
                    (ordinary + historicalIllnessEvents).distinctBy { it.id }
                } catch (e: IntervalsApiException) {
                    if (athleteId == session.selectedAthleteId.value) {
                        val detail = session.loadErrorText(e)
                        mutableState.update {
                            it.copy(
                                events = emptyList(),
                                eventsError =
                                    AvailabilityService.COULD_NOT_READ +
                                        if (session.oauth) detail else detail.replaceFirst("intervals.icu ", "it "),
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

    /** Creates a shared SICK or INJURED calendar event for the selected athlete. */
    fun reportInjury(
        startDate: LocalDate,
        note: String,
        today: LocalDate,
        kind: SpanKind = SpanKind.INJURED,
        availability: Availability = Availability.NORMAL,
    ): Job {
        if (write?.isActive == true ||
            spans.state.value.editor != null ||
            spans.state.value.removal != null
        ) {
            mutableState.update { it.copy(error = "Close the open time-off editor before reporting an injury.") }
            return completedJob()
        }
        val errors = if (startDate > today) mapOf(FIELD_START to START_AFTER_TODAY) else emptyMap()
        mutableState.update { it.copy(fieldErrors = errors, error = null, notice = null) }
        if (errors.isNotEmpty()) return completedJob()
        if (kind !in setOf(SpanKind.INJURED, SpanKind.SICK)) {
            mutableState.update { it.copy(error = "Choose injury or illness.") }
            return completedJob()
        }
        if (!spans.openNew(startDate, today, today, kind, activeInjuryReport = true)) {
            mutableState.update { it.copy(error = "Another time-off change is in progress. Try again.") }
            return completedJob()
        }
        spans.setAvailability(availability)
        spans.setNote(note.trim())
        mutableState.update { it.copy(error = null, fieldErrors = emptyMap()) }
        return saveInjurySpan() ?: completedJob()
    }

    /** Ends a calendar injury/illness event on [resolvedOn], or resolves a legacy local report. */
    suspend fun resolveInjury(
        injury: InjuryReport,
        resolvedOn: LocalDate,
        today: LocalDate,
    ): Boolean {
        if (write?.isActive == true ||
            spans.state.value.editor != null ||
            spans.state.value.removal != null
        ) {
            mutableState.update { it.copy(error = "Close the open time-off editor before resolving an injury.") }
            return false
        }
        val errors =
            buildMap {
                if (resolvedOn > today) put(FIELD_RESOLVED, RESOLVED_AFTER_TODAY)
                if (resolvedOn < injury.startDate) put(FIELD_RESOLVED, RESOLVED_BEFORE_START)
            }
        mutableState.update { it.copy(fieldErrors = errors, error = null, notice = null) }
        if (errors.isNotEmpty()) return false
        val eventId = injury.calendarEventId
        if (eventId == null) {
            resolveLegacyInjury(resolvedOn).join()
            return resolveInjurySucceeded()
        }
        val athleteId = session.selectedAthleteId.value
        val selectionEpoch = session.selectionEpoch
        val span =
            state.value.events.singleOrNull { it.eventId == eventId }
                ?: try {
                    EventSpans
                        .spans(
                            session.eventsOverlapping(
                                injury.startDate,
                                today,
                                athleteId,
                            ),
                        ).singleOrNull { it.eventId == eventId }
                } catch (e: IntervalsApiException) {
                    if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
                        mutableState.update { it.copy(error = session.loadErrorText(e)) }
                    }
                    null
                }
        if (athleteId != session.selectedAthleteId.value || selectionEpoch != session.selectionEpoch) return false
        if (span == null) {
            mutableState.update { it.copy(error = "This calendar entry could not be found. Analyse again before resolving it.") }
            return false
        }
        if (!span.injuryReportEvent && span.first == resolvedOn) {
            removeSameDayInjury(span)
            return resolveInjurySucceeded()
        }
        spans.openEdit(span, allowLongInjuryReportSpan = span.injuryReportEvent)
        if (spans.state.value.editor
                ?.shown
                ?.eventId != eventId
        ) {
            mutableState.update { it.copy(error = "Another time-off change is in progress. Try again.") }
            return false
        }
        val last = resolvedOn.minus(1, DateTimeUnit.DAY)
        spans.setLast(if (span.injuryReportEvent) maxOf(span.first, last) else last)
        if (span.injuryReportEvent) spans.markInjuryReportResolved(resolvedOn)
        val save = saveInjurySpan() ?: return false
        save.join()
        return resolveInjurySucceeded()
    }

    /** Checks an uncertain injury-event write without resending it. */
    fun checkInjuryAgain(): Job? {
        val check = spans.checkAgain() ?: return null
        return scope.launch {
            check.join()
            settleInjurySpan()
        }
    }

    private suspend fun removeSameDayInjury(span: CalendarSpan) {
        spans.openRemoval(span)
        spans.confirmRemoval()?.join()
        val removal = spans.state.value.removal
        val message = removal?.error ?: removal?.notice ?: state.value.notice
        if (removal != null) spans.cancel()
        if (message != null || removal != null) {
            mutableState.update { it.copy(error = message ?: "The calendar entry was not removed. Check it before retrying.") }
        }
    }

    /** The hidden span editor is closed after terminal outcomes; an uncertain create stays open for Check again. */
    private fun saveInjurySpan(): Job? {
        val save = spans.save()
        if (save == null) {
            val editor = spans.state.value.editor
            if (editor?.fieldErrors?.isNotEmpty() == true) {
                mutableState.update { it.copy(error = editor.fieldErrors.values.joinToString()) }
                spans.cancel()
            }
            return null
        }
        return scope.launch {
            save.join()
            settleInjurySpan()
        }
    }

    private fun settleInjurySpan() {
        val editor = spans.state.value.editor
        if (editor == null) {
            mutableState.update { it.copy(error = null, fieldErrors = emptyMap()) }
            return
        }
        val message = editor.error ?: editor.notice ?: editor.fieldErrors.values.firstOrNull()
        if (editor.unconfirmed != null) {
            mutableState.update { it.copy(error = message ?: "The calendar change could not be confirmed. Check again before retrying.") }
            return
        }
        spans.cancel()
        mutableState.update { it.copy(error = message ?: "The calendar change was not saved. Check it before retrying.") }
    }

    /** Resolves a legacy local injury report identified by its start date. */
    suspend fun resolveInjury(
        injuryStart: LocalDate,
        resolvedOn: LocalDate,
        today: LocalDate,
    ): Boolean = resolveInjury(InjuryReport(injuryStart, "", null), resolvedOn, today)

    private fun resolveInjurySucceeded(): Boolean =
        state.value.error == null &&
            state.value.fieldErrors.isEmpty() &&
            spans.state.value.editor == null &&
            spans.state.value.removal == null

    /** Resolves active pre-migration reports; new reports are always calendar events. */
    private fun resolveLegacyInjury(resolvedOn: LocalDate): Job =
        storeReports { reports ->
            reports.map { report -> if (report.resolvedOn == null) report.copy(resolvedOn = resolvedOn.toString()) else report }
        }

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
        val selectionEpoch = session.selectionEpoch
        return scope
            .launch {
                if (athleteId != session.selectedAthleteId.value || selectionEpoch != session.selectionEpoch) return@launch
                var changed = false
                val saved =
                    try {
                        session
                            .updateAthleteSettings(athleteId) { s ->
                                transform(s.injuryReports)?.let { s.copy(injuryReports = it) } ?: s.also { changed = true }
                            }.injuryReports
                    } catch (e: PreferencesException) {
                        if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
                            mutableState.update { it.copy(error = e.message) }
                        }
                        return@launch
                    }
                if (changed) {
                    if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
                        mutableState.update { it.copy(reports = saved, error = REPORT_CHANGED) }
                    }
                    return@launch
                }
                if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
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
        /** How far ahead of today the list reads span events (availability SPEC D25). */
        const val DAYS_AHEAD = 730L

        /** The ordinary time-off list keeps all calendar events from the previous year. */
        const val EVENTS_BACK_DAYS = 365L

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

        /** The same line in a phone frame or after a touch, where a drag starts with a long press (T2); see [addFromCalendarHint]. */
        const val ADD_FROM_CALENDAR_ANY_POINTER = "Add from the Calendar: tap or click a day, or press and hold, then drag across days."
    }
}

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
