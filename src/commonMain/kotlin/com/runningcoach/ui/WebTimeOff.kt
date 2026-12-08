package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.LocalDate

@Composable
internal fun WebTimeOffChangeEffect(
    changes: Int,
    onChanged: () -> Unit,
) {
    LaunchedEffect(changes) {
        if (changes > 0) onChanged()
    }
}

/**
 * A browser write whose outcome is not known yet, for [athleteId]: a sick, injured or holiday entry being added
 * ([create]), changed or deleted, or a threshold pace change. [label] names it; [paceSecPerMi] is a threshold change's
 * pace, which the list shows in the display unit.
 */
internal data class PendingWrite(
    val id: String,
    val athleteId: String,
    val label: String,
    val create: Boolean = false,
    val paceSecPerMi: Double? = null,
)

/** The pending writes listed, whether a check or release is running, and what the last one said. */
internal data class PendingWritesState(
    val pending: List<PendingWrite> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

/**
 * The browser writes of one kind left in doubt by a lost answer or a closed tab. [refresh] lists them again and
 * settles any a read can prove arrived; [check] reads one again; [release] is only for after the user checked
 * intervals.icu and accepts that the earlier request could still arrive. None of them sends a write.
 */
internal interface PendingWrites {
    val state: StateFlow<PendingWritesState>

    suspend fun refresh()

    suspend fun check(write: PendingWrite)

    suspend fun release(write: PendingWrite)
}

/**
 * The browser's threshold pace writes. [write] is the Suggestions threshold card's write, to call only after the user
 * confirmed it in [ThresholdConfirm]: it reserves the athlete's sport settings and safety history, records the change
 * before the PUT, and keeps it pending until the read-back matches or the user releases it here.
 */
internal interface WebThreshold : PendingWrites {
    suspend fun write(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ): AcceptResult
}

/** The web calendar's span gestures and drawer: the marked range of a drag, and the last save's receipt or notice. */
internal data class CalendarSpanState(
    val range: RangeDrag? = null,
    val receipt: String? = null,
    val notice: String? = null,
)

/**
 * The web calendar's sick, injured and holiday entries, as the desktop calendar adds, edits and deletes them: a click
 * or drag on empty day space opens [spans]' editor, and a write's result selects the saved entry with its receipt, or
 * closes the drawer with a line on the page. [select] is where those selections go; [onChanged] runs after any write
 * that may have changed the calendar.
 */
internal class CalendarSpans(
    session: TimeOffSession,
    scope: CoroutineScope,
    private val onChanged: () -> Unit,
) {
    private val mutable = MutableStateFlow(CalendarSpanState())
    val state: StateFlow<CalendarSpanState> = mutable.asStateFlow()
    private var known: List<CalendarSpan> = emptyList()
    private var today: LocalDate? = null

    /** Shows a selection in the calendar's drawer; the shell sets it. */
    var select: (CalendarSelection?) -> Unit = {}

    val spans =
        SpanEditorHolder(
            session,
            scope,
            known = { known },
            onResult = ::written,
            readKnown = { athleteId, first, last -> EventSpans.spans(session.eventsOverlapping(first, last, athleteId)) },
        )

    /** The spans on the grid now, which the editor names when they overlap its days, and the athlete's today. */
    fun calendarLoaded(calendar: CalendarState) {
        known =
            calendar.weeks
                .flatMap { it.days }
                .flatMap { it.spans }
                .map { it.span }
                .distinctBy { it.eventId to it.kind }
        today = calendar.today
    }

    /** The user chose another chip, span or month: the editor closes with nothing sent, and the receipt goes. */
    fun selectionChanged() {
        spans.cancel()
        mutable.update { it.copy(receipt = null, notice = null) }
    }

    fun clickDay(date: LocalDate) = openNew(date, date)

    fun startRange(date: LocalDate) = mutable.update { it.copy(range = RangeDrag(date, date)) }

    fun rangeTo(date: LocalDate?) = mutable.update { it.copy(range = it.range?.copy(to = date)) }

    fun endRange() {
        val days = state.value.range?.days
        mutable.update { it.copy(range = null) }
        days?.let { openNew(it.start, it.endInclusive) }
    }

    fun edit(span: CalendarSpan) {
        mutable.update { it.copy(receipt = null, notice = null) }
        spans.openEdit(span)
    }

    fun delete(span: CalendarSpan) {
        mutable.update { it.copy(receipt = null, notice = null) }
        spans.openRemoval(span)
    }

    private fun openNew(
        first: LocalDate,
        last: LocalDate,
    ) {
        val today = today ?: return
        mutable.update { it.copy(receipt = null, notice = null) }
        spans.openNew(first, last, today)
    }

    private fun written(result: SpanWriteResult) {
        when (result) {
            is SpanWriteResult.Saved -> {
                select(CalendarSelection.Span(SpanEntry(result.span, result.span.first)))
                mutable.update { it.copy(receipt = SPAN_SAVED) }
            }
            SpanWriteResult.Removed -> select(null)
            SpanWriteResult.Gone -> {
                select(null)
                mutable.update { it.copy(notice = SPAN_GONE) }
            }
            is SpanWriteResult.Unconfirmed ->
                if (spans.state.value.editor == null) {
                    select(null)
                    mutable.update { it.copy(notice = result.message) }
                }
            else -> Unit
        }
        // A create's Check again that finds it changed in intervals.icu settles it too, which the pending list follows.
        val settledCreate =
            result is SpanWriteResult.Changed &&
                spans.state.value.editor
                    ?.externalId != null ||
                result is SpanWriteResult.NotWritable &&
                result.reason == AvailabilityService.FOUND_NOT_A_SPAN
        if (result.mayHaveWritten || settledCreate) onChanged()
    }
}

/** What the browser shows of Time off, the calendar's span editing and the threshold writes. */
internal class WebTimeOff(
    val holder: TimeOffHolder,
    val calendar: CalendarSpans,
    val spanRecovery: PendingWrites,
    val threshold: WebThreshold,
    /** Counts the changes after which the calendar and Dashboard read again. */
    val changes: StateFlow<Int>,
)

/** Shown with the browser's Time off list: what it can't know. */
internal const val WEB_TIME_OFF_NOTE =
    "Away periods and legacy injury reports are kept only in this browser. New injury and illness reports are shared through intervals.icu."

/** The pending list's explanation of what the earlier request can still do. */
internal const val COULD_STILL_ARRIVE = "Check intervals.icu first. The earlier request could still arrive after release."
