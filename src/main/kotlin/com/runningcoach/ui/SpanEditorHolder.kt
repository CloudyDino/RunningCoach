package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.SpanFields
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.SpanKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** What a span editor's notice says when an identical entry is on the calendar already (availability SPEC AC 26). */
internal const val ALREADY_THERE = "Already on your calendar."

/** What the calendar's drawer says once an entry was saved and read back as sent (AC 27). */
internal const val SPAN_SAVED = "Saved to intervals.icu."

/** What the editor says when the event changed in intervals.icu since it opened, which it shows again (AC 40). */
internal const val SPAN_CHANGED = "This changed in intervals.icu; check it and save again."

/** What shows once the event edited or deleted is no longer in intervals.icu (AC 41). */
internal const val SPAN_GONE = "This entry is no longer in intervals.icu."

/** What the editor says when Check again found no entry as it was sent, so Save may send it again (SEC-1). */
internal const val SPAN_NOT_THERE = "It isn't in intervals.icu as sent; check the calendar, then save again."

/** The field error for more covered days than [MAX_SPAN_DAYS] (AC 15). */
internal const val TOO_MANY_DAYS = "Keep it to 366 days or fewer."

/** The most days one entry may cover, so a year typed wrong never writes a span of years (SPEC D5). */
internal const val MAX_SPAN_DAYS = 366

/** The question a removal asks of the entry labelled [label] covering [dates] (AC 44, 66, 72). */
internal fun removalQuestion(
    label: String,
    dates: String,
): String = "Delete $label, $dates? This can't be undone."

/**
 * The span editor, open for [athleteId] as selected at selection epoch [selection], on a new entry or on the span event
 * [shown] as it opened (availability SPEC AC 10–18, 33): the typed values, the [overlaps] line, field errors, whether it
 * is [saving], and the last save's [notice] (the event changed, or the entry is there already) or [error]. [minutesTouched]
 * is set once the max minutes are typed in, so an untouched Limited cap is kept as it was (AC 38). [unconfirmed] holds a
 * new entry as sent once its save was not confirmed and no event is known to edit: Save is blocked until Check again
 * reads whether it is there (SEC-1).
 */
data class SpanEditor(
    val athleteId: String,
    val selection: Long,
    val shown: CalendarSpan?,
    val kind: SpanKind,
    val first: LocalDate,
    val last: LocalDate,
    val availability: Availability,
    val minutes: String = "",
    val minutesTouched: Boolean = false,
    val note: String = "",
    val overlaps: String? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val saving: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val unconfirmed: SpanFields? = null,
) {
    /** Whether the max minutes field applies: only a Limited entry has a cap (AC 12). */
    val maxMinutesEnabled: Boolean get() = availability == Availability.LIMITED
}

/** The confirmation of [span]'s removal, for [athleteId] at selection epoch [selection] (AC 44–48). */
data class SpanRemoval(
    val athleteId: String,
    val selection: Long,
    val span: CalendarSpan,
    val removing: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
)

/** The open editor or removal confirmation, at most one of them. */
data class SpanEditing(
    val editor: SpanEditor? = null,
    val removal: SpanRemoval? = null,
) {
    val open: Boolean get() = editor != null || removal != null
}

/**
 * Adds, edits and deletes the selected athlete's sick, injured and holiday events through [service] (availability SPEC
 * F1), for the calendar's drawer and Settings alike. [known] gives the spans the editor names when they overlap its days
 * (AC 17); when [readKnown] is given, it reads the spans over the editor's own days, for that athlete, each time they
 * change, so the line also names those [known] never read (COR-5). [onResult] runs for the athlete still selected with
 * every result of a save or removal, after the editor or confirmation took it. Selecting another athlete closes both
 * with nothing sent (AC 49).
 */
class SpanEditorHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val service: AvailabilityService = AvailabilityService(session),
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
    ) {
        if (busy) return
        val start = minOf(first, last)
        val kind = if (start > today) SpanKind.HOLIDAY else SpanKind.SICK
        open(
            SpanEditor(
                session.selectedAthleteId.value,
                session.selectionEpoch,
                null,
                kind,
                start,
                maxOf(first, last),
                Availability.UNAVAILABLE,
            ),
        )
    }

    /** Opens the editor on the span event [span] as the app reads it (AC 33). */
    fun openEdit(span: CalendarSpan) {
        if (busy) return
        open(
            SpanEditor(
                session.selectedAthleteId.value,
                session.selectionEpoch,
                span,
                span.kind,
                span.first.toJavaLocalDate(),
                span.last.toJavaLocalDate(),
                span.availability,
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
                service.create(fields, editor.athleteId, editor.selection)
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
        return send(editor, fields) { service.recheck(fields, editor.athleteId, editor.selection) }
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
                    ChronoUnit.DAYS.between(editor.first, editor.last) >= MAX_SPAN_DAYS -> put(AwayPeriodsHolder.FIELD_DATES, TOO_MANY_DAYS)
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
            editor.first.toKotlinLocalDate(),
            editor.last.toKotlinLocalDate(),
            editor.availability,
            if (keptCap) shown.capSec else minutes?.let { it.toInt() * SECONDS_PER_MINUTE },
            name,
            editor.note.trim().ifEmpty { null },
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
                            it.first != first.toKotlinLocalDate() || it.last != last.toKotlinLocalDate()
                        }?.let { " intervals.icu shows ${spanDates(it)}." }
                val pending = if (read == null && shown == null) sent else null
                copy(shown = read ?: shown, error = result.message + dates.orEmpty(), unconfirmed = pending)
            }
            SpanWriteResult.AlreadyThere -> copy(notice = ALREADY_THERE)
            is SpanWriteResult.Changed ->
                copy(
                    kind = result.fresh.kind,
                    first = result.fresh.first.toJavaLocalDate(),
                    last = result.fresh.last.toJavaLocalDate(),
                    availability = result.fresh.availability,
                ).loaded(result.fresh)
                    .copy(notice = SPAN_CHANGED)
            is SpanWriteResult.NotWritable -> copy(error = result.reason)
            is SpanWriteResult.Failure -> copy(error = result.message)
            SpanWriteResult.Busy -> copy(error = CHANGE_BUSY)
        }

    /** Sends the confirmed removal (AC 45–48); the confirmation closes once it is done or the event is gone. */
    fun confirmRemoval(): Job? {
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
                .filter { it.eventId != shown?.eventId && it.first <= last.toKotlinLocalDate() && it.last >= first.toKotlinLocalDate() }
        val line = others.joinToString("; ") { "${SpanEntry(it, it.first.toJavaLocalDate()).label}, ${spanDates(it)}" }
        return copy(overlaps = line.takeIf { others.isNotEmpty() }?.let { "$OVERLAPS$it" })
    }

    private companion object {
        const val OVERLAPS = "Overlaps: "
    }
}

/** Whether this result may follow a write, after which what reads span events is out of date (availability SPEC AC 53, 75). */
internal val SpanWriteResult.mayHaveWritten: Boolean
    get() =
        this is SpanWriteResult.Saved ||
            this is SpanWriteResult.Unconfirmed ||
            this == SpanWriteResult.Removed ||
            this is SpanWriteResult.Failure

/** [span]'s covered days as the calendar's span detail shows them. */
internal fun spanDates(span: CalendarSpan): String = SpanEntry(span, span.first.toJavaLocalDate()).dates

/**
 * The event category the editor writes for [kind]. Mapped explicitly rather than by `valueOf`, whose reflective lookup
 * of `values()` the release build's ProGuard step can strip. The editor never offers an away period.
 */
internal fun categoryOf(kind: SpanKind): AvailabilityCategory =
    when (kind) {
        SpanKind.SICK -> AvailabilityCategory.SICK
        SpanKind.INJURED -> AvailabilityCategory.INJURED
        SpanKind.HOLIDAY -> AvailabilityCategory.HOLIDAY
        SpanKind.AWAY -> error("An away period is not an intervals.icu event")
    }
