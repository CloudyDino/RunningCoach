package com.runningcoach.ui

import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.SpanKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlin.math.roundToInt

/**
 * Adds, edits and deletes the selected athlete's sick, injured and holiday events through [service] (availability SPEC
 * F1), for the calendar's drawer and Settings alike. [known] gives the spans the editor names when they overlap its days
 * (AC 17); when [readKnown] is given, it reads the spans over the editor's own days, for that athlete, each time they
 * change, so the line also names those [known] never read (COR-5). [onResult] runs for the athlete still selected with
 * every result of a save or removal, after the editor or confirmation took it. Selecting another athlete closes both
 * with nothing sent (AC 49).
 */
class SpanEditorHolder(
    private val session: TimeOffSession,
    private val scope: CoroutineScope,
    private val service: AvailabilityService = session.availability,
    private val known: () -> List<CalendarSpan> = { emptyList() },
    private val onResult: (SpanWriteResult) -> Unit = {},
    private val readKnown: (suspend (athleteId: String, first: LocalDate, last: LocalDate) -> List<CalendarSpan>)? = null,
) {
    private val mutableState = MutableStateFlow(SpanEditing())
    val state: StateFlow<SpanEditing> = mutableState.asStateFlow()

    /** The read of the spans over the editor's days in progress, which the next change of its days replaces. */
    private var overlapRead: Job? = null

    init {
        session.onAthleteChange(scope) { mutableState.value = SpanEditing() }
    }

    /** Whether a save or removal is running, which nothing may replace. */
    private val busy: Boolean get() = state.value.editor?.saving == true || state.value.removal?.removing == true

    /**
     * Opens the editor on a new entry over [first] through [last] in either order: Holiday when it starts after
     * [today], else Sick, Unavailable, no cap and no note (AC 10).
     */
    fun openNew(
        first: LocalDate,
        last: LocalDate,
        today: LocalDate,
        kind: SpanKind? = null,
        activeInjuryReport: Boolean = false,
    ): Boolean {
        if (busy) return false
        val start = minOf(first, last)
        val initialKind = kind ?: if (start > today) SpanKind.HOLIDAY else SpanKind.SICK
        require(initialKind in SPAN_KINDS)
        open(
            SpanEditor(
                session.selectedAthleteId.value,
                session.selectionEpoch,
                null,
                initialKind,
                start,
                maxOf(first, last),
                Availability.UNAVAILABLE,
                intentId = session.newCreateIntent(),
                activeInjuryReport = activeInjuryReport,
            ),
        )
        return true
    }

    /** Opens the editor on the span event [span] as the app reads it (AC 33). */
    fun openEdit(
        span: CalendarSpan,
        allowLongInjuryReportSpan: Boolean = false,
    ) {
        if (busy) return
        open(
            SpanEditor(
                session.selectedAthleteId.value,
                session.selectionEpoch,
                span,
                span.kind,
                span.first,
                span.last,
                span.availability,
                externalId = span.externalId,
                activeInjuryReport = span.activeInjuryReport,
                allowLongInjuryReportSpan = allowLongInjuryReportSpan && span.injuryReportEvent,
            ).loaded(span),
        )
    }

    /** Asks to delete the span event [span] (AC 44). */
    fun openRemoval(span: CalendarSpan) {
        if (busy) return
        mutableState.value = SpanEditing(removal = SpanRemoval(session.selectedAthleteId.value, session.selectionEpoch, span))
    }

    private fun open(editor: SpanEditor) {
        mutableState.value = SpanEditing(editor = editor.withOverlaps())
        readOverlaps()
    }

    fun setKind(kind: SpanKind) = edit { it.copy(kind = kind) }

    fun setFirst(date: LocalDate) {
        edit { it.copy(first = date).withOverlaps() }
        readOverlaps()
    }

    fun setLast(date: LocalDate) {
        edit { it.copy(last = date).withOverlaps() }
        readOverlaps()
    }

    /**
     * Reads the spans over the open editor's days in one read and names those it finds in the "Overlaps:" line too, while
     * the editor is still on those days and that entry (COR-5); a read that fails leaves the line as [known] gives it.
     */
    private fun readOverlaps() {
        val read = readKnown ?: return
        val editor = state.value.editor ?: return
        overlapRead?.cancel()
        if (editor.last < editor.first) return
        overlapRead =
            scope.launch {
                val spans =
                    try {
                        read(editor.athleteId, editor.first, editor.last)
                    } catch (e: IntervalsApiException) {
                        return@launch
                    }
                mutableState.update { s ->
                    val now =
                        s.editor?.takeIf {
                            it.first == editor.first &&
                                it.last == editor.last &&
                                it.shown?.eventId == editor.shown?.eventId
                        }
                    s.copy(editor = now?.withOverlaps(spans) ?: s.editor)
                }
            }
    }

    fun setAvailability(availability: Availability) = edit { it.copy(availability = availability) }

    fun markInjuryReportResolved(resolvedOn: LocalDate) =
        edit { it.copy(externalId = InjuryCalendarReport.resolvedId(it.externalId, resolvedOn)) }

    fun setMinutes(text: String) = edit { it.copy(minutes = text, minutesTouched = true) }

    fun setNote(text: String) = edit { it.copy(note = text) }

    /** Closes the editor and the confirmation, sending nothing (AC 18, 44); not while either is being sent. */
    fun cancel() {
        if (!busy) mutableState.value = SpanEditing()
    }

    private fun edit(transform: (SpanEditor) -> SpanEditor) =
        mutableState.update { s -> s.copy(editor = s.editor?.takeUnless { it.saving }?.let(transform) ?: s.editor) }

    /**
     * Saves the editor's entry (AC 13–16, 19–43): dates out of order, more than [MAX_SPAN_DAYS] days, or Limited minutes
     * other than blank or a whole 1–600 show a field error and send nothing; an untouched Limited cap of the event edited
     * is kept as it was. A new entry is named after its type; an edit keeps the event's name unless the type changed and
     * it was named after the old type (AC 39).
     */
    fun save(): Job? {
        val editor = state.value.editor?.takeUnless { it.saving || it.unconfirmed != null } ?: return null
        val fields = fields(editor) ?: return null
        val shown = editor.shown
        return send(editor, fields) {
            if (shown == null) {
                service.create(fields, editor.athleteId, editor.selection, editor.intentId)
            } else {
                service.update(shown, fields, editor.athleteId, editor.selection)
            }
        }
    }

    /**
     * Reads whether the new entry whose save was not confirmed is there as sent (SEC-1): found, the editor closes as
     * saved; not found, Save may send it again.
     */
    fun checkAgain(): Job? {
        val editor = state.value.editor?.takeUnless { it.saving } ?: return null
        val fields = editor.unconfirmed ?: return null
        return send(editor, fields) { service.recheck(fields, editor.athleteId, editor.selection, editor.intentId, editor.externalId) }
    }

    /**
     * The fields [editor] saves, after its checks (AC 13–16): dates out of order, more than [MAX_SPAN_DAYS] days, or
     * Limited minutes other than blank or a whole 1–600 show a field error and give null.
     */
    private fun fields(editor: SpanEditor): SpanFields? {
        val shown = editor.shown
        val keptCap = shown != null && !editor.minutesTouched && editor.maxMinutesEnabled && shown.availability == Availability.LIMITED
        val minutes = editor.minutes.trim().takeIf { editor.maxMinutesEnabled && !keptCap && it.isNotEmpty() }
        val errors =
            buildMap {
                when {
                    editor.last < editor.first -> put(AwayPeriodsHolder.FIELD_DATES, AwayPeriodsHolder.DATES_ORDER_MESSAGE)
                    editor.first.daysTo(editor.last) >= MAX_SPAN_DAYS && !editor.allowLongInjuryReportSpan ->
                        put(AwayPeriodsHolder.FIELD_DATES, TOO_MANY_DAYS)
                }
                if (minutes != null && minutes.toIntOrNull() !in AwayPeriodsHolder.MAX_MINUTES) {
                    put(AwayPeriodsHolder.FIELD_MAX_MINUTES, AwayPeriodsHolder.MAX_MINUTES_MESSAGE)
                }
            }
        mutableState.update { s -> s.copy(editor = s.editor?.copy(fieldErrors = errors)) }
        if (errors.isNotEmpty()) return null
        val name =
            when {
                shown == null -> editor.kind.displayName
                editor.kind != shown.kind && shown.name.trim().equals(shown.kind.displayName, ignoreCase = true) -> editor.kind.displayName
                else -> shown.name
            }
        return SpanFields(
            categoryOf(editor.kind),
            editor.first,
            editor.last,
            editor.availability,
            if (keptCap) shown.capSec else minutes?.let { it.toInt() * SECONDS_PER_MINUTE },
            name,
            editor.note.trim().ifEmpty { null },
            editor.activeInjuryReport && shown == null,
            editor.externalId,
        )
    }

    /** Runs [write] of [fields] for [editor], which shows it saving meanwhile and takes its result. */
    private fun send(
        editor: SpanEditor,
        fields: SpanFields,
        write: suspend () -> SpanWriteResult,
    ): Job {
        mutableState.update { s -> s.copy(editor = s.editor?.copy(saving = true, notice = null, error = null)) }
        return scope.launch {
            val result =
                try {
                    write()
                } finally {
                    mutableState.update { s -> s.copy(editor = s.editor?.copy(saving = false)) }
                }
            if (session.selectedAthleteId.value != editor.athleteId) return@launch
            mutableState.update { s -> s.copy(editor = s.editor?.saved(result, fields)) }
            onResult(result)
        }
    }

    /**
     * This editor once its save or Check again of [sent] returned [result]: closed once saved or gone, else open with
     * what it said (SPEC-2). An entry not confirmed edits the event written from then on; with none known, a new one is
     * blocked until Check again tells whether it is there (SEC-1).
     */
    private fun SpanEditor.saved(
        result: SpanWriteResult,
        sent: SpanFields,
    ): SpanEditor? =
        when (result) {
            is SpanWriteResult.Saved, SpanWriteResult.Gone, SpanWriteResult.Removed -> null
            // Check again found no entry as sent: Save may send it again.
            SpanWriteResult.NotThere -> copy(unconfirmed = null, notice = SPAN_NOT_THERE)
            // Written though not as sent: it edits the event as read now, and names the dates intervals.icu shows.
            is SpanWriteResult.Unconfirmed -> {
                val read = result.span
                val dates =
                    read
                        ?.takeIf {
                            it.first != first || it.last != last
                        }?.let { " intervals.icu shows ${spanDates(it)}." }
                val pending = if (read == null && shown == null) sent else null
                copy(
                    shown = read ?: shown,
                    error = result.message + dates.orEmpty(),
                    unconfirmed = pending,
                    externalId = result.externalId ?: externalId,
                )
            }
            SpanWriteResult.AlreadyThere -> copy(notice = ALREADY_THERE)
            is SpanWriteResult.Changed ->
                copy(
                    kind = result.fresh.kind,
                    first = result.fresh.first,
                    last = result.fresh.last,
                    availability = result.fresh.availability,
                ).loaded(result.fresh)
                    .copy(notice = SPAN_CHANGED, unconfirmed = null)
            is SpanWriteResult.NotWritable -> copy(error = result.reason)
            is SpanWriteResult.Failure -> copy(error = result.message)
            SpanWriteResult.Busy -> copy(error = CHANGE_BUSY)
        }

    /** Sends the confirmed removal (AC 45–48); [onRemoved] runs when it is done or the event is already gone. */
    fun confirmRemoval(onRemoved: (SpanWriteResult) -> Unit = {}): Job? {
        val removal = state.value.removal?.takeUnless { it.removing } ?: return null
        mutableState.update { s -> s.copy(removal = s.removal?.copy(removing = true, notice = null, error = null)) }
        return scope.launch {
            val result =
                try {
                    service.remove(removal.span, removal.athleteId, removal.selection)
                } finally {
                    mutableState.update { s -> s.copy(removal = s.removal?.copy(removing = false)) }
                }
            if (session.selectedAthleteId.value != removal.athleteId) return@launch
            mutableState.update { s -> s.copy(removal = s.removal?.removed(result)) }
            onResult(result)
            if ((result == SpanWriteResult.Removed || result == SpanWriteResult.Gone) && session.selectionEpoch == removal.selection) {
                onRemoved(result)
            }
        }
    }

    /** This confirmation once its removal returned [result] (AC 46–48). */
    private fun SpanRemoval.removed(result: SpanWriteResult): SpanRemoval? =
        when (result) {
            // Answered but not read back: asking to delete it again would mislead, so the page says what is known (COR-8).
            SpanWriteResult.Removed, SpanWriteResult.Gone, is SpanWriteResult.Saved, is SpanWriteResult.Unconfirmed -> null
            is SpanWriteResult.Changed -> copy(span = result.fresh, notice = SPAN_CHANGED)
            is SpanWriteResult.NotWritable -> copy(error = result.reason)
            is SpanWriteResult.Failure -> copy(error = result.message)
            SpanWriteResult.AlreadyThere, SpanWriteResult.NotThere -> this
            SpanWriteResult.Busy -> copy(error = CHANGE_BUSY)
        }

    /** This editor with [span]'s cap in whole minutes, rounded to the nearest, and its note as typed values (AC 33). */
    private fun SpanEditor.loaded(span: CalendarSpan): SpanEditor =
        copy(
            shown = span,
            minutes = span.capSec?.let { (it.toDouble() / SECONDS_PER_MINUTE).roundToInt().toString() }.orEmpty(),
            minutesTouched = false,
            note = span.note.orEmpty(),
        ).withOverlaps()

    /**
     * This editor with its "Overlaps:" line: each span [known] or [read] holds, but the one edited, that covers any of its
     * days, by label and dates (AC 17); none when no span does.
     */
    private fun SpanEditor.withOverlaps(read: List<CalendarSpan> = emptyList()): SpanEditor {
        val others =
            (known() + read)
                .distinctBy { it.eventId }
                .filter { it.eventId != shown?.eventId && it.first <= last && it.last >= first }
        val line = others.joinToString("; ") { "${SpanEntry(it, it.first).label}, ${spanDates(it)}" }
        return copy(overlaps = line.takeIf { others.isNotEmpty() }?.let { "$OVERLAPS$it" })
    }

    private companion object {
        const val OVERLAPS = "Overlaps: "
    }
}
