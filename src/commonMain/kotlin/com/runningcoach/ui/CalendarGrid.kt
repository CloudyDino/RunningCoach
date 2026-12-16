package com.runningcoach.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputEventHandler
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.paceSecPerMi
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChipShape
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.SpanBar
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.Motion
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.weekFigure
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.format.DayOfWeekNames
import kotlin.math.roundToLong

internal val DrawerWidth = 300.dp
private val WeekColumnWidth = 116.dp

/** How far below the page top the overlaid detail opens, clear of the header. */
internal val DrawerTop = 72.dp

/** Shown over the grid while the preferences cannot be read, so away periods are missing from it (it still shows). */
internal const val AWAY_UNREADABLE_NOTE = "Away periods couldn't be loaded, so the calendar doesn't shade them."

/**
 * How strongly a day cell under a dragged chip is tinted, so the day it would move to shows (move SPEC AC 18), and a day
 * a drag across empty day space marks (availability SPEC AC 3).
 */
internal const val DROP_TARGET_ALPHA = 0.16f

/** How strongly a chip shows in its own cell while a lifted copy of it is dragged or moved away (move SPEC AC 18, 22). */
internal const val MOVING_ALPHA = 0.35f

/** How strongly a chip on the grid shows, [MOVING_ALPHA] while a lifted copy of it is away; for tests. */
internal val ChipAlpha = SemanticsPropertyKey<Float>("ChipAlpha")
private var SemanticsPropertyReceiver.chipAlpha by ChipAlpha

/** How strongly a planned workout on a sick or injured day that restricts training shows (AC 28; SPEC AC 20). */
internal const val DE_EMPHASISED_ALPHA = 0.4f

/** The zones the legend explains, in order; strides join them only when the month has a strides chip (CA-7). */
private val LEGEND_ZONES = listOf(Zone.E, Zone.M, Zone.SUB_T, Zone.T, Zone.I, Zone.R)

/** Whether a key event of [key] and [type] closes the overlaid drawer: Esc as it goes down (SPEC AC 112). */
internal fun dismissesDrawer(
    key: Key,
    type: KeyEventType,
): Boolean = key == Key.Escape && type == KeyEventType.KeyDown

/**
 * A span bar's piece or agenda row as assistive technology reads it: what the span is and the days it covers, on every
 * piece, and [SELECTED] while its detail shows.
 */
internal fun spanSpokenLabel(
    entry: SpanEntry,
    selected: Boolean = false,
): String = listOfNotNull(entry.label, agendaRange(entry.span.first, entry.span.last), SELECTED.takeIf { selected }).joinToString(", ")

/** The theme's scrim over the page behind the overlaid drawer; a click on it calls [onDismiss]. */
@Composable
internal fun BoxScope.Scrim(onDismiss: () -> Unit) {
    Box(
        Modifier
            .matchParentSize()
            .background(MaterialTheme.colorScheme.scrim)
            .clickable(
                remember { MutableInteractionSource() },
                null,
                role = Role.Button,
                onClickLabel = "Close details",
                onClick = onDismiss,
            ).semantics { contentDescription = "Close details" },
    )
}

/**
 * The drawer over the grid, scrolling when taller than the window: it takes focus as [opened], the selection or the span
 * editor, opens and whenever [focusKey] changes, so Esc reaches it and calls [onEscape], which closes an open move
 * preview or picker first (SPEC AC 112, move SPEC AC 70, 71).
 */
@Composable
internal fun OverlayDrawer(
    opened: Any?,
    focusKey: Any?,
    onEscape: () -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val focus = remember { FocusRequester() }
    Box(
        modifier
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                dismissesDrawer(event.key, event.type).also { if (it) onEscape() }
            },
    ) {
        Surface(shape = MaterialTheme.shapes.large, shadowElevation = Elevation.overlay, color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.verticalScroll(rememberScrollState())) { content() }
        }
    }
    LaunchedEffect(opened, focusKey) { focus.requestFocus() }
}

@Composable
internal fun Legend(
    showStates: Boolean,
    showStrides: Boolean,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xl), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        (LEGEND_ZONES + listOfNotNull(Zone.STRIDE.takeIf { showStrides })).forEach { LegendItem(it.displayName, ext.zone(it)) }
        LegendItem("Race", ext.race)
        if (showStates) {
            Box(Modifier.width(Spacing.l))
            Muted("Tinted = done · outlined = planned · dashed = missed")
        }
    }
}

/**
 * The month grid; a chip [draggable] says may move can be dragged onto a day, a lifted copy following the pointer and
 * the day's cell marked while it is over it, and let go there it calls [onDrop] with that day, or null outside the grid
 * (move SPEC AC 18–21). Over a day holding a chip it would swap with, that chip flies to the dragged chip's place at
 * once, and back once the pointer leaves the day (user feedback 2026-12-05). The [shown] sessions of a move fly to their
 * new places and stay there while it shows: a swap's to each other's, a move's into its new day (AC 22). A click or a
 * drag on empty day space goes to [dayGestures], and the days of a drag across them are [marked] (availability SPEC AC
 * 1–5).
 */
@Composable
internal fun MonthGridView(
    weeks: List<CalendarWeek>,
    selection: CalendarSelection?,
    strips: Boolean,
    modifier: Modifier,
    onSelect: (CalendarSelection) -> Unit,
    draggable: (DayEntry) -> Boolean,
    shown: List<MoveChange>,
    marked: ClosedRange<LocalDate>?,
    dayGestures: DayGestures,
    selectionEnabled: Boolean = true,
    onDrop: (DayEntry, LocalDate?) -> Unit,
) {
    // With [strips] the week column becomes a strip above each week; below Compact chips show their title only.
    val compact = LocalWindowWidth.current < Breakpoints.Compact
    val colors = MaterialTheme.colorScheme
    val cells = remember(weeks) { mutableStateMapOf<LocalDate, Rect>() }
    // The chips' bounds by date and workout, and where a chip moved into each day would sit, for this month's grid: a
    // grid rebuilt for the month keeps them, so a shown move's copies stay put; another month's starts afresh (COR-4).
    val month = weeks.firstOrNull()?.monday
    val chips = remember(month) { mutableStateMapOf<Pair<LocalDate, Long>, Rect>() }
    val slots = remember(month) { mutableStateMapOf<LocalDate, Offset>() }
    var origin by remember { mutableStateOf(Offset.Zero) }
    // A drag, the chip it hovers to swap with, and those flying home after it left them, all end once the grid is
    // rebuilt or the month changes under them, the lifted copies with them (COR-4).
    var drag by remember(weeks) { mutableStateOf<ChipDrag?>(null) }
    var hover by remember(weeks) { mutableStateOf<SwapFlight?>(null) }
    val homing = remember(weeks) { mutableStateMapOf<ChipKey, SwapFlight>() }
    // Where the dragged chip's copy was let go, so its flight into the day starts under the pointer.
    var released by remember(weeks) { mutableStateOf<Pair<ChipKey, Offset>?>(null) }
    val target = drag?.let { dropTarget(cells, it.point) }
    val flights = if (drag != null) listOfNotNull(hover) else swapFlights(shown, weeks, chips, slots)
    val copies = flights + homing.values.filter { h -> flights.none { it.key == h.key } }
    val moving = copies.map { it.entry }.toSet() + listOfNotNull(drag?.entry)

    // The chip [next] hovers to swap with flies over; the one it hovered before, if another, flies home.
    fun hovering(next: ChipDrag?) {
        val flight = next?.let { hoverFlight(it, dropTarget(cells, it.point), weeks, chips, draggable) }
        hover?.takeIf { it.key != flight?.key }?.let { homing[it.key] = it.home() }
        flight?.let { homing.remove(it.key) }
        hover = flight
    }
    val chipDrag =
        ChipDragging(
            draggable,
            onStart = { entry, bounds, at ->
                drag = ChipDrag.start(entry, bounds, at)
                released = null
            },
            onMove = { by ->
                drag = drag?.movedBy(by)
                hovering(drag)
            },
            onEnd = {
                drag?.let { dragged ->
                    val day = dropTarget(cells, dragged.point)
                    // Let go over the hovered chip's day, it stays in the dragged chip's place while the move is checked.
                    hover?.takeIf { it.entry.date != day }?.let { homing[it.key] = it.home() }
                    hover = null
                    if (day != null && day != dragged.entry.date) released = chipKey(dragged.entry) to dragged.topLeft
                    onDrop(dragged.entry, day)
                }
                drag = null
            },
            onCancel = {
                hovering(null)
                drag = null
            },
        )
    Box(
        modifier
            // Unclipped: with the grid's top scrolled out of view its clipped bounds would place every point too low.
            .onGloballyPositioned { origin = it.positionInRoot() }
            .onEmptyDays({ point -> dropTarget(cells, origin + point) }, dayGestures),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.large)
                .border(1.dp, ext.hairline, MaterialTheme.shapes.large)
                .background(colors.surface),
        ) {
            Row(Modifier.fillMaxWidth().background(ext.sidebar)) {
                DayOfWeek.entries.forEach { day ->
                    Cap(
                        DayOfWeekNames.ENGLISH_ABBREVIATED.names[day.ordinal],
                        Modifier.weight(1f).padding(horizontal = Spacing.ml, vertical = Spacing.m),
                    )
                }
                if (!strips) Cap("Week", Modifier.width(WeekColumnWidth).padding(horizontal = Spacing.ml, vertical = Spacing.m))
            }
            Hairline()
            weeks.forEach { week ->
                if (strips) {
                    WeekStrip(week)
                    Hairline()
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    week.days.forEach { day ->
                        DayCell(
                            day,
                            selection,
                            compact,
                            Modifier.weight(1f).fillMaxHeight().onGloballyPositioned { cells[day.date] = it.boundsInRoot() },
                            onSelect,
                            dropTarget = day.date == target,
                            marked = marked?.contains(day.date) == true,
                            onMarkTimeOff = dayGestures.onClick,
                            chipDrag = chipDrag,
                            moving = moving,
                            chips = chips,
                            slots = slots,
                            selectionEnabled = selectionEnabled,
                        )
                    }
                    if (!strips) WeekSummary(week, Modifier.width(WeekColumnWidth).fillMaxHeight())
                }
                Hairline()
            }
        }
        copies.forEach { copy ->
            key(copy.key) {
                val start = released?.takeIf { it.first == copy.key }?.second ?: copy.from.topLeft
                FlyingChip(copy, start, origin, compact) {
                    if (released?.first == copy.key) released = null
                    // Home again after the pointer left its day, the copy goes and the chip shows in full.
                    if (homing[copy.key] == copy) homing.remove(copy.key)
                }
            }
        }
        drag?.let { LiftedChip(it.entry, it.bounds.size, it.topLeft - origin, compact) }
    }
}

/**
 * A copy of [flight]'s chip lifted over the grid, whose top-left is at [origin] in the root: it starts at [start] and
 * flies over [Motion.swap] to [SwapFlight.to], and again whenever that changes, then calls [onArrived].
 */
@Composable
private fun FlyingChip(
    flight: SwapFlight,
    start: Offset,
    origin: Offset,
    compact: Boolean,
    onArrived: () -> Unit,
) {
    val at = remember { Animatable(start, Offset.VectorConverter) }
    val arrived by rememberUpdatedState(onArrived)
    LaunchedEffect(flight.to.topLeft) {
        at.animateTo(flight.to.topLeft, Motion.swap())
        arrived()
    }
    LiftedChip(flight.entry, flight.from.size, at.value - origin, compact)
}

/**
 * A copy of [entry]'s chip of [size] lifted over the grid at [offset] from its top-left: dragged, or on its way in a
 * swap. It takes no pointer input, so the gesture and the chips under it keep theirs.
 */
@Composable
private fun LiftedChip(
    entry: DayEntry,
    size: Size,
    offset: Offset,
    compact: Boolean,
) {
    val dpSize = with(LocalDensity.current) { size.toDpSize() }
    Box(
        Modifier
            .offset { offset.round() }
            .size(dpSize)
            .shadow(Elevation.lifted, ChipShape)
            .background(MaterialTheme.colorScheme.surface, ChipShape),
    ) {
        EntryChip(entry, Modifier.fillMaxWidth(), compact = compact)
    }
}

/**
 * What a chip's drag reports to the grid: whether it may be [draggable], its start with the chip's bounds and where in
 * it the pointer went down, moves, end and cancel.
 */
internal class ChipDragging(
    val draggable: (DayEntry) -> Boolean,
    val onStart: (DayEntry, Rect, Offset) -> Unit,
    val onMove: (Offset) -> Unit,
    val onEnd: () -> Unit,
    val onCancel: () -> Unit,
)

/** What a press on empty day space reports to the calendar, by the day under the pointer (availability SPEC AC 1–5). */
internal class DayGestures(
    val onClick: (LocalDate) -> Unit,
    val onStart: (LocalDate) -> Unit,
    val onMove: (LocalDate?) -> Unit,
    val onEnd: () -> Unit,
)

/**
 * A primary press on empty day space, the day [dayAt] finds under a point of this element (null outside every day),
 * reported to [gestures] (availability SPEC AC 1–4, SPEC-8): a press a chip or a span bar took is theirs, so a chip's
 * drag still moves it. With the mouse, let go before the pointer moves the platform's drag slop it is a click on its day,
 * else a range drag following the pointer until it is let go. By touch the gesture is the page's until it is held for
 * the platform's long-press timeout, so a swipe still scrolls: a tap is a click on its day, and a long press starts the
 * range drag, from then on consumed.
 */
@Composable
internal fun Modifier.onEmptyDays(
    dayAt: (Offset) -> LocalDate?,
    gestures: DayGestures,
): Modifier {
    // The gesture outlives recompositions, so it reports through the grid's latest cells and callbacks.
    val at by rememberUpdatedState(dayAt)
    val current by rememberUpdatedState(gestures)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.isConsumed) return@awaitEachGesture
            if (down.type.isTouch) {
                touchOnEmptyDays(down, { at(it) }, { current })
                return@awaitEachGesture
            }
            if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val day = at(down.position) ?: return@awaitEachGesture
            var dragging = false
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                if (change == null || !change.pressed) {
                    // A pointer lost mid-drag ends it with nothing marked.
                    if (dragging && change == null) current.onMove(null)
                    if (dragging) {
                        current.onEnd()
                    } else if (change != null) {
                        current.onClick(day)
                    }
                    return@awaitEachGesture
                }
                if (!dragging && (change.position - down.position).getDistance() >= viewConfiguration.touchSlop) {
                    dragging = true
                    current.onStart(day)
                }
                if (dragging) {
                    change.consume()
                    current.onMove(at(change.position))
                }
            }
        }
    }
}

/** Touch and the stylus, whose presses wait for a long press before they drag, so a swipe can scroll the page. */
private val PointerType.isTouch: Boolean get() = this == PointerType.Touch || this == PointerType.Stylus

/** How a touch [down] went before the long-press timeout: let go where it went down, moved off, or [Held] there. */
private sealed interface TouchHold {
    data object Tap : TouchHold

    data object Cancelled : TouchHold

    data class Held(
        val position: Offset,
    ) : TouchHold
}

/**
 * Waits up to the platform's long-press timeout for touch [down] without consuming anything, so the page can still
 * take a swipe: let go first it is a [TouchHold.Tap] (unless something else took the release), moved the touch slop or
 * lost it is [TouchHold.Cancelled], and still held where it went down it is [TouchHold.Held].
 */
private suspend fun AwaitPointerEventScope.awaitTouchHold(down: PointerInputChange): TouchHold {
    var position = down.position
    return withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var outcome: TouchHold? = null
        while (outcome == null) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
            outcome =
                when {
                    change == null -> TouchHold.Cancelled
                    !change.pressed -> if (change.isConsumed) TouchHold.Cancelled else TouchHold.Tap
                    (change.position - down.position).getDistance() >= viewConfiguration.touchSlop -> TouchHold.Cancelled
                    else -> null.also { position = change.position }
                }
        }
        outcome
    } ?: TouchHold.Held(position)
}

/**
 * A touch on empty day space (availability SPEC AC 1–4): a tap clicks its day; a long press starts a range on it that
 * follows the touch, consumed so the page no longer scrolls, until it is let go; lost mid-drag it ends with nothing marked.
 */
private suspend fun AwaitPointerEventScope.touchOnEmptyDays(
    down: PointerInputChange,
    dayAt: (Offset) -> LocalDate?,
    gestures: () -> DayGestures,
) {
    val day = dayAt(down.position) ?: return
    when (awaitTouchHold(down)) {
        TouchHold.Cancelled -> return
        TouchHold.Tap -> return gestures().onClick(day)
        is TouchHold.Held -> gestures().onStart(day)
    }
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
        if (change == null) {
            gestures().onMove(null)
            return gestures().onEnd()
        }
        change.consume()
        if (!change.pressed) return gestures().onEnd()
        gestures().onMove(dayAt(change.position))
    }
}

/**
 * [entry]'s chip dragged as [chipDrag] reports it, in window coordinates; a chip that may not move starts no drag (move
 * SPEC AC 19). The mouse drags it once it moves the drag slop; touch lifts it after the platform's long-press timeout,
 * so a swipe over a chip still scrolls the page, then it follows the touch, consumed, until it is let go.
 */
@Composable
internal fun Modifier.dragToMove(
    entry: DayEntry,
    chipDrag: ChipDragging,
): Modifier {
    if (!chipDrag.draggable(entry)) return this
    var bounds by remember { mutableStateOf(Rect.Zero) }
    // The gesture outlives recompositions, so it reports to the grid's latest cells.
    val current by rememberUpdatedState(chipDrag)
    return onGloballyPositioned { bounds = it.boundsInRoot() }
        .nonTouchPointerInput(entry) {
            detectDragGestures(
                onDragStart = { at -> current.onStart(entry, bounds, at) },
                onDragEnd = { current.onEnd() },
                onDragCancel = { current.onCancel() },
                onDrag = { change, by ->
                    change.consume()
                    current.onMove(by)
                },
            )
        }.pointerInput(entry) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!down.type.isTouch) return@awaitEachGesture
                val held = awaitTouchHold(down) as? TouchHold.Held ?: return@awaitEachGesture
                current.onStart(entry, bounds, held.position)
                var last = held.position
                while (true) {
                    // A tooltip may take the first event after a long press, so positions count even when consumed.
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                    if (change == null) return@awaitEachGesture current.onCancel()
                    change.consume()
                    if (change.position != last) current.onMove(change.position - last)
                    last = change.position
                    if (!change.pressed) return@awaitEachGesture current.onEnd()
                }
            }
        }
}

/**
 * Pointer input running [block], as [pointerInput] with [key] does, for every pointer but touch and the stylus, which
 * pass it by: a detector there keeps exactly its mouse behaviour while touch is handled apart.
 */
private fun Modifier.nonTouchPointerInput(
    key: Any?,
    block: suspend PointerInputScope.() -> Unit,
): Modifier = this then NonTouchPointerInputElement(key, block)

private class NonTouchPointerInputElement(
    private val key: Any?,
    private val block: suspend PointerInputScope.() -> Unit,
) : ModifierNodeElement<NonTouchPointerInputNode>() {
    override fun create() = NonTouchPointerInputNode(block)

    override fun update(node: NonTouchPointerInputNode) = node.restart(block)

    // As pointerInput's keys: a new block alone, as each recomposition makes, keeps the running gesture.
    override fun equals(other: Any?) = other is NonTouchPointerInputElement && other.key == key

    override fun hashCode() = key.hashCode()
}

private class NonTouchPointerInputNode(
    block: suspend PointerInputScope.() -> Unit,
) : DelegatingNode(),
    PointerInputModifierNode {
    private val input = delegate(SuspendingPointerInputModifierNode(PointerInputEventHandler { block() }))

    fun restart(block: suspend PointerInputScope.() -> Unit) {
        input.pointerInputEventHandler = PointerInputEventHandler { block() }
        input.resetPointerInputHandler()
    }

    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (pointerEvent.changes.none { it.type.isTouch }) input.onPointerEvent(pointerEvent, pass, bounds)
    }

    override fun onCancelPointerInput() = input.onCancelPointerInput()

    override fun onDensityChange() = input.onDensityChange()

    override fun onViewConfigurationChange() = input.onViewConfigurationChange()
}

@Composable
private fun DayCell(
    day: CalendarDay,
    selection: CalendarSelection?,
    compact: Boolean,
    modifier: Modifier,
    onSelect: (CalendarSelection) -> Unit,
    dropTarget: Boolean,
    marked: Boolean,
    onMarkTimeOff: (LocalDate) -> Unit,
    chipDrag: ChipDragging,
    moving: Set<DayEntry>,
    chips: MutableMap<Pair<LocalDate, Long>, Rect>,
    slots: MutableMap<LocalDate, Offset>,
    selectionEnabled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val background =
        when {
            dropTarget || marked -> colors.primary.copy(alpha = DROP_TARGET_ALPHA)
            day.isToday -> colors.primary.copy(alpha = 0.07f)
            !day.inMonth -> ext.sidebar.copy(alpha = 0.7f)
            else -> colors.surface
        }
    Column(
        modifier
            .heightIn(min = if (compact) 92.dp else 112.dp)
            .background(background)
            .border(0.5.dp, colors.outlineVariant)
            .padding(Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Box(
            Modifier
                .markTimeOff(day, marked, onMarkTimeOff, enabled = selectionEnabled)
                .size(22.dp)
                .clip(CircleShape)
                .background(if (day.isToday) colors.primary else colors.primary.copy(alpha = 0f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${day.date.day}",
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (day.isToday) FontWeight.Medium else FontWeight.Normal),
                color =
                    when {
                        day.isToday -> colors.onPrimary
                        day.inMonth -> colors.onSurfaceVariant
                        else -> ext.faint
                    },
            )
        }
        val selectedSpanId = (selection as? CalendarSelection.Span)?.entry?.span?.eventId
        day.spans.forEach { entry ->
            // A day cell cuts the label short, a Limited cap first; hovering any piece of the bar shows all of it.
            val chosen = entry.span.eventId == selectedSpanId
            WithTooltip(entry.label) {
                SpanBar(
                    entry.label.takeIf { entry.showsLabel },
                    ext.span(entry.span.kind),
                    starts = entry.starts,
                    ends = entry.ends,
                    modifier = Modifier.fillMaxWidth(),
                    selected = chosen,
                    light = entry.light,
                    hatched = entry.hatched,
                    description = spanSpokenLabel(entry, chosen),
                    onClick = { onSelect(CalendarSelection.Span(entry)) },
                    enabled = selectionEnabled,
                )
            }
        }
        val selectedEntry = (selection as? CalendarSelection.Entry)?.entry
        day.entries.forEach { entry ->
            val unshared = UNSHARED_DETAIL.takeIf { entry.state == EntryState.UNSHARED }
            val tooltip = listOfNotNull(entry.kindLabel, entry.title, entry.offTargetLabel(LocalUnits.current), unshared)
            WithTooltip(tooltip.joinToString(" · ")) {
                val alpha =
                    when {
                        entry in moving -> MOVING_ALPHA
                        entry.deEmphasised -> DE_EMPHASISED_ALPHA
                        else -> 1f
                    }
                EntryChip(
                    entry,
                    Modifier
                        .fillMaxWidth()
                        .alpha(alpha)
                        .semantics { chipAlpha = alpha }
                        .onGloballyPositioned { bounds ->
                            (entry.workout?.id ?: entry.event?.id)?.let { chips[entry.date to it] = bounds.boundsInRoot() }
                        }.dragToMove(entry, chipDrag)
                        .focusesDetailFromKeyboard(entry),
                    compact = compact,
                    selected = entry == selectedEntry,
                    moving = entry in moving,
                    onClick = { onSelect(CalendarSelection.Entry(entry)) },
                    enabled = selectionEnabled,
                )
            }
        }
        // Where a chip moved into this day shows while its move does, below the day's own.
        // Its position, unclipped: an empty box's bounds in the root clip to nothing.
        Box(Modifier.fillMaxWidth().onGloballyPositioned { slots[day.date] = it.positionInRoot() })
    }
}

@Composable
private fun WeekSummary(
    week: CalendarWeek,
    modifier: Modifier,
) {
    Column(
        modifier
            .background(ext.sidebar)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
            .padding(horizontal = Spacing.ml, vertical = Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Cap(week.monday.format(Dates.dayMonth))
        WeekFigure(week)
        if (week.plannedDistanceM > 0) ThinBar((week.doneDistanceM / week.plannedDistanceM).toFloat(), ext.data1)
        if (week.missed > 0) Tag("${week.missed} missed")
        if (week.planned > 0) Muted("${week.done} of ${week.planned} done")
        if (week.planned == 0 && week.doneDistanceM == 0.0) Muted("Rest week", color = ext.faint)
    }
}

/** The week's distance: done out of planned, done alone, or planned alone before any run. */
@Composable
internal fun WeekFigure(week: CalendarWeek) {
    val units = LocalUnits.current
    val done = week.doneDistanceM > 0 || week.plannedDistanceM == 0.0
    val suffix =
        when {
            done && week.plannedDistanceM > 0 -> " / ${units.distance(week.plannedDistanceM)} ${units.distanceLabel}"
            done -> " ${units.distanceLabel}"
            else -> " ${units.distanceLabel} planned"
        }
    Row(verticalAlignment = Alignment.Bottom) {
        Text(units.distance(if (done) week.doneDistanceM else week.plannedDistanceM), style = MaterialTheme.typography.weekFigure)
        Text(
            suffix,
            style = MaterialTheme.typography.caption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 1.dp),
        )
    }
}

@Composable
private fun WeekStrip(week: CalendarWeek) {
    Row(
        Modifier.fillMaxWidth().background(ext.sidebar).padding(horizontal = Spacing.ml, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        Cap(week.monday.format(Dates.dayMonth))
        WeekFigure(week)
        if (week.plannedDistanceM > 0) {
            Box(Modifier.width(90.dp)) { ThinBar((week.doneDistanceM / week.plannedDistanceM).toFloat(), ext.data1) }
        }
        if (week.missed > 0) Tag("${week.missed} missed")
    }
}

/**
 * Whether the drawer shows a workout's text from the start: only for a workout with no structured [doc] (SPEC AC 109).
 * A doc with no steps shows no steps either, and keeps its text behind the toggle.
 */
internal fun showsTextAtFirst(doc: WorkoutDoc?): Boolean = doc == null

/** One step: its zone swatch, what it is and its pace. */
@Composable
internal fun StepLine(step: StepRow) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        ZoneDot(step.zone?.let { ext.zone(it) } ?: ext.zoneRest)
        Text(step.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        step.pace?.let { Text(it, style = DataStyles.small, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** The plan picker's label for [folder]: its name and, when its record names one, its training method (CA-6). */
internal fun pickerLabel(
    folder: FolderSnapshot,
    method: MethodId?,
): String = listOfNotNull(folder.name, method?.displayName).joinToString(" · ")

/** An away period's detail action, which opens Settings, where away periods are edited (availability SPEC AC 32). */
internal const val MANAGE_IN_SETTINGS = "Manage in Settings"

/**
 * The detail table's rows: label, planned, done; a row only for figures one side has. A done elapsed time says so
 * ("1:10:00 elapsed"), as it sits beside the run's moving pace (COR-3).
 */
internal fun plannedAgainstDone(
    entry: DayEntry,
    units: Units,
): List<List<String>> {
    val run = entry.activity?.let { runCells(it, units) }
    val activity = entry.activity
    val doneTime = run?.time?.let { if (activity?.elapsedTimeSec != null) "$it $ELAPSED" else it } ?: MISSING
    return listOfNotNull(
        if (entry.isNonRunWorkout) {
            null
        } else {
            listOf("Distance", entry.plannedDistanceM?.let(units::distanceWithUnit) ?: MISSING, run?.distance ?: MISSING)
                .takeIf { entry.plannedDistanceM != null || activity?.distanceM != null }
        },
        listOf(
            if (entry.isNonRunWorkout) "Duration" else "Time",
            entry.plannedTimeSec?.let { formatDuration(it.roundToLong()) } ?: MISSING,
            doneTime,
        ).takeIf { entry.plannedTimeSec != null || (activity?.elapsedTimeSec ?: activity?.movingTimeSec) != null },
        activity?.paceSecPerMi?.let { listOf("Pace", "", units.pace(it)) },
        run?.takeIf { it.heartRate != MISSING }?.let { listOf("Avg HR", "", it.heartRate) },
    )
}
