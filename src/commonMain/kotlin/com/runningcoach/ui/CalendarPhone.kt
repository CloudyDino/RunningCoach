package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.runningcoach.domain.SpanKind
import com.runningcoach.ui.components.BottomSheet
import com.runningcoach.ui.components.LocalPanelBare
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth

/**
 * The phone Calendar's own state, the same in every shell (PLAN phase 4): the days a long press then a drag marks, held
 * for [rangeBar] once let go, and the requests to bring today's week into view.
 */
@Stable
internal class PhoneCalendarState {
    var range by mutableStateOf<RangeDrag?>(null)
    var ranging by mutableStateOf(false)
    var todayRequests by mutableIntStateOf(0)
    internal var scrolledMonth: YearMonth? = null

    /** Brings today's week to the top of the agenda, as Today does on the month already shown. */
    fun showToday() {
        todayRequests++
    }
}

/**
 * The [PhoneCalendarState] of a Calendar showing [month] of [athlete]'s: a new month or another athlete drops a marked
 * range, so its bar never marks the days for the wrong athlete, and once [month] has loaded (no longer [loading]) its
 * today's week is brought into view, once a month, while [active].
 */
@Composable
internal fun rememberPhoneCalendar(
    month: YearMonth?,
    loading: Boolean,
    active: Boolean,
    athlete: String?,
): PhoneCalendarState {
    val state = remember { PhoneCalendarState() }
    LaunchedEffect(month, athlete) {
        state.range = null
        state.ranging = false
    }
    LaunchedEffect(active, month, loading) {
        if (active && month != null && !loading && state.scrolledMonth != month) {
            state.scrolledMonth = month
            state.todayRequests++
        }
    }
    return state
}

/**
 * The bar pinned under the agenda once a long press and a drag have marked days and let go, while [open] (no move or
 * delete check open, no editor): Mark away and Injury go to [onMark] with the days and their kind, Cancel drops them.
 * Null while nothing is offered.
 */
internal fun PhoneCalendarState.rangeBar(
    open: Boolean,
    onMark: (ClosedRange<LocalDate>, SpanKind) -> Unit,
): (@Composable () -> Unit)? {
    val days = range?.days?.takeIf { open && !ranging } ?: return null
    val mark = { kind: SpanKind ->
        range = null
        onMark(days, kind)
    }
    return { AgendaRangeBar(days, { mark(SpanKind.HOLIDAY) }, { mark(SpanKind.INJURED) }, { range = null }) }
}

/**
 * The phone Calendar's agenda over [weeks], with [state]'s gestures: while [open], a tap on empty day space goes to
 * [onClickDay], a long press then a drag marks days for [rangeBar], and a card [draggable] says may move, lifted by a long
 * press and let go on another day, goes to [onDrop] with that day, as a chip dropped on the grid.
 */
@Composable
internal fun PhoneCalendarAgenda(
    state: PhoneCalendarState,
    weeks: List<CalendarWeek>,
    selection: CalendarSelection?,
    open: Boolean,
    draggable: (DayEntry) -> Boolean,
    onSelect: (CalendarSelection) -> Unit,
    onClickDay: (LocalDate) -> Unit,
    onDrop: (DayEntry, LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    selectionEnabled: Boolean = true,
) {
    CalendarAgenda(
        weeks,
        selection,
        modifier,
        onSelect,
        { open && draggable(it) },
        state.range?.days,
        DayGestures(
            {
                if (open) {
                    state.range = null
                    onClickDay(it)
                }
            },
            {
                if (open) {
                    state.range = RangeDrag(it, it)
                    state.ranging = true
                }
            },
            // Over a week's header or a span's row the range keeps its last day.
            { day -> day?.let { state.range = state.range?.copy(to = it) } },
            { state.ranging = false },
        ),
        state.todayRequests,
        selectionEnabled = selectionEnabled,
    ) { entry, date ->
        if (open && date != null && date != entry.date) onDrop(entry, date)
    }
}

/** A Calendar's [detail] (a workout's, a span's or the time-off editor) in a bottom sheet on a phone; Back, Esc or a tap outside goes to [onDismiss]. */
@Composable
internal fun CalendarDetailSheet(
    detail: @Composable () -> Unit,
    onDismiss: () -> Unit,
) {
    BottomSheet(onDismiss) { CompositionLocalProvider(LocalPanelBare provides true) { detail() } }
}
