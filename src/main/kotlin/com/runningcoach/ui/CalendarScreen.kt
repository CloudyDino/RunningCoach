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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import com.runningcoach.app.AvailabilityService
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.paceSecPerMi
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.ChipShape
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.SpanBar
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.WorkoutProfile
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.Motion
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.detailTitle
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.weekFigure
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToLong

private val DrawerWidth = 300.dp
private val WeekColumnWidth = 116.dp

/** How far below the page top the overlaid detail opens, clear of the header. */
private val DrawerTop = 72.dp

/** Shown over the grid while the preferences cannot be read, so away periods are missing from it (it still shows). */
internal const val AWAY_UNREADABLE_NOTE = "Away periods couldn't be loaded, so the calendar doesn't shade them."

/**
 * How strongly a day cell under a dragged chip is tinted, so the day it would move to shows (move SPEC AC 18), and a day
 * a drag across empty day space marks (availability SPEC AC 3).
 */
private const val DROP_TARGET_ALPHA = 0.16f

/** Whether a drag across empty day space marks the day; for tests (availability SPEC AC 3). */
internal val DayMarked = SemanticsPropertyKey<Boolean>("DayMarked")
private var SemanticsPropertyReceiver.dayMarked by DayMarked

/** How strongly a chip shows in its own cell while a lifted copy of it is dragged or moved away (move SPEC AC 18, 22). */
internal const val MOVING_ALPHA = 0.35f

/** How strongly a chip on the grid shows, [MOVING_ALPHA] while a lifted copy of it is away; for tests. */
internal val ChipAlpha = SemanticsPropertyKey<Float>("ChipAlpha")
private var SemanticsPropertyReceiver.chipAlpha by ChipAlpha

/** How strongly a planned workout on a sick or injured day that restricts training shows (AC 28; SPEC AC 20). */
private const val DE_EMPHASISED_ALPHA = 0.4f

/** The zones the legend explains, in order; strides join them only when the month has a strides chip (CA-7). */
private val LEGEND_ZONES = listOf(Zone.E, Zone.M, Zone.SUB_T, Zone.T, Zone.I, Zone.R)

/**
 * The month grid (Monday first) with week totals, plan folder choice and a workout detail panel, under [athleteName];
 * docked, the panel shows today's or the next workout until one is chosen (CA-12), and overlaid over a scrim, Esc or a
 * click on the scrim closes it (SPEC AC 112). A click or drag on empty day space opens the span editor in the panel, and
 * an away period's detail offers [onManageAway], which opens Settings (availability SPEC AC 1–9, 32).
 */
@Composable
fun CalendarScreen(
    holder: CalendarHolder,
    athleteName: String? = null,
    onManageAway: () -> Unit = {},
) {
    val state by holder.state.collectAsState()
    val editing by holder.spans.state.collectAsState()
    val editor = editing.editor
    val width = LocalWindowWidth.current
    // From the Wide width the detail docks beside the grid; below it, it overlays the grid, whose weeks become strips so
    // the drawer leaves each week's summary in view.
    val docked = width >= Breakpoints.Wide
    val selection = state.shownSelection(docked)
    // The docked default entry offers its move as a chosen chip does.
    LaunchedEffect(selection, state.selection == null) { holder.showDefault(selection) }
    val detail: (@Composable () -> Unit)? =
        when {
            editor != null -> {
                { SpanEditorSection(editor, holder.spans) }
            }
            selection is CalendarSelection.Entry -> {
                {
                    val workoutId = selection.entry.workout?.id
                    WorkoutDetail(selection.entry, holder::clearSelection, state.deviations[workoutId].orEmpty()) {
                        val move = state.move?.takeIf { it.workoutId == workoutId }
                        val delete = state.delete?.takeIf { it.workoutId == workoutId }
                        // An open move hides the deletion (availability SPEC AC 86), and an open delete check the move.
                        if (delete?.open != true) move?.let { MoveSection(it, holder) }
                        if (move?.open != true) delete?.let { DeleteSection(it, holder) }
                        state.loose?.takeIf { it.eventId == selection.entry.event?.id }?.let {
                            LooseWorkoutSection(
                                it,
                                state.weeks,
                                holder,
                            )
                        }
                    }
                }
            }
            selection is CalendarSelection.Span -> {
                {
                    val removal = editing.removal?.takeIf { it.span.eventId == selection.entry.span.eventId }
                    SpanDetail(selection.entry, holder, removal, state.spanReceipt, onManageAway)
                }
            }
            else -> null
        }
    val month = state.month
    Box(Modifier.fillMaxHeight()) {
        Page(
            month?.format(Dates.monthYear) ?: "Calendar",
            context = athleteName,
            loading = state.loading,
            // Month navigation sits by the title it changes, the plan picker at the far right (SPEC AC 111).
            titleActions = {
                IconAction(AppIcons.ChevronLeft, "Previous month", { holder.stepMonth(-1) })
                IconAction(AppIcons.ChevronRight, "Next month", { holder.stepMonth(1) })
                AppButton("Today", { holder.showToday() })
            },
            actions = {
                IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading)
                if (state.folders.isNotEmpty()) {
                    val folder = state.folders.firstOrNull { it.id == state.selectedFolderId }
                    // No other plan while a move saves or a deletion is sent, so its outcome stays in view (move-B RR-2, COR-4).
                    state.lockHint?.let { Muted(it, Modifier.align(Alignment.CenterVertically)) }
                    Dropdown<FolderSnapshot?>(
                        state.folders,
                        folder,
                        { f -> f?.let { pickerLabel(it, state.methods[it.id]) } ?: "No plan" },
                        { f -> f?.let { holder.selectFolder(it.id) } },
                        Modifier.widthIn(max = 340.dp),
                        prefix = "Plan",
                        enabled = state.lockHint == null,
                        subtitleOf = { f -> "Applied".takeIf { f != null && f.id == state.appliedPlanId } },
                    )
                }
            },
        ) {
            // From the Medium width the legend also explains the chip states.
            val strides = state.weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
            Legend(width >= Breakpoints.Medium, strides)
            state.error?.let { ErrorText(it) }
            state.unfinishedDeletes.forEach { UnfinishedDeleteNotice(it, state.retrying, holder) }
            state.retryError?.let { Notice(it, tone = Tone.DANGER) }
            state.spanNotice?.let { Notice(it, tone = Tone.ATTENTION) }
            if (state.awayUnreadable) Notice(AWAY_UNREADABLE_NOTE, tone = Tone.ATTENTION)
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                val moved = shownMove(state.move, state.weeks, holder::draggable)
                MonthGridView(
                    // The week column follows the sessions shown on their new dates (QA-20).
                    previewWeeks(state.weeks, moved),
                    selection,
                    strips = !docked,
                    Modifier.weight(1f),
                    holder::select,
                    holder::draggable,
                    moved,
                    state.range?.days,
                    DayGestures(holder::clickDay, holder::startRange, holder::rangeTo, holder::endRange),
                ) { entry, day ->
                    holder.drop(entry, day)
                }
                if (docked) {
                    Box(Modifier.width(DrawerWidth)) {
                        if (detail == null) {
                            Panel(Modifier.fillMaxWidth()) {
                                Cap("Workout")
                                Muted("Select a workout to see its steps and how it went.", small = false)
                            }
                        } else {
                            detail()
                        }
                    }
                }
            }
            if (state.weeks.isEmpty() && !state.loading) Muted("Nothing on the calendar for this month.")
        }
        if (!docked && detail != null) {
            Scrim(holder::clearSelection)
            val pad = pagePadding()
            OverlayDrawer(
                // The editor takes the focus as it opens, not as its fields change.
                if (editor != null) SpanEditor::class else selection,
                // A control that had the focus goes as the picker, the preview, the delete check or a span's delete
                // confirmation opens or closes, so the drawer takes it back.
                listOf(
                    state.move?.let { it.picking to (it.preview != null) },
                    state.delete?.preview != null,
                    editing.removal != null,
                    state.loose?.let { it.picking to (it.preview != null) },
                ),
                holder::escape,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(start = pad, top = DrawerTop, end = pad, bottom = pad)
                    .widthIn(max = DrawerWidth),
                detail,
            )
        }
    }
}

/** Whether a key event of [key] and [type] closes the overlaid drawer: Esc as it goes down (SPEC AC 112). */
internal fun dismissesDrawer(
    key: Key,
    type: KeyEventType,
): Boolean = key == Key.Escape && type == KeyEventType.KeyDown

/** The theme's scrim over the page behind the overlaid drawer; a click on it calls [onDismiss]. */
@Composable
private fun BoxScope.Scrim(onDismiss: () -> Unit) {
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
private fun OverlayDrawer(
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
private fun Legend(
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
private fun MonthGridView(
    weeks: List<CalendarWeek>,
    selection: CalendarSelection?,
    strips: Boolean,
    modifier: Modifier,
    onSelect: (CalendarSelection) -> Unit,
    draggable: (DayEntry) -> Boolean,
    shown: List<MoveChange>,
    marked: ClosedRange<LocalDate>?,
    dayGestures: DayGestures,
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
            .onGloballyPositioned { origin = it.boundsInRoot().topLeft }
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
                        day.getDisplayName(TextStyle.SHORT, Locale.UK),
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
                            chipDrag = chipDrag,
                            moving = moving,
                            chips = chips,
                            slots = slots,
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
private class ChipDragging(
    val draggable: (DayEntry) -> Boolean,
    val onStart: (DayEntry, Rect, Offset) -> Unit,
    val onMove: (Offset) -> Unit,
    val onEnd: () -> Unit,
    val onCancel: () -> Unit,
)

/** What a press on empty day space reports to the calendar, by the day under the pointer (availability SPEC AC 1–5). */
private class DayGestures(
    val onClick: (LocalDate) -> Unit,
    val onStart: (LocalDate) -> Unit,
    val onMove: (LocalDate?) -> Unit,
    val onEnd: () -> Unit,
)

/**
 * A primary press on empty day space, the day [dayAt] finds under a point of this element (null outside every day),
 * reported to [gestures] (availability SPEC AC 1–4, SPEC-8): a press a chip or a span bar took is theirs, so a chip's
 * drag still moves it; let go before the pointer moves the platform's drag slop it is a click on its day, else a range
 * drag following the pointer until it is let go.
 */
@Composable
private fun Modifier.onEmptyDays(
    dayAt: (Offset) -> LocalDate?,
    gestures: DayGestures,
): Modifier {
    // The gesture outlives recompositions, so it reports through the grid's latest cells and callbacks.
    val at by rememberUpdatedState(dayAt)
    val current by rememberUpdatedState(gestures)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.isConsumed || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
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

/** [entry]'s chip dragged as [chipDrag] reports it, in window coordinates; a chip that may not move starts no drag (move SPEC AC 19). */
@Composable
private fun Modifier.dragToMove(
    entry: DayEntry,
    chipDrag: ChipDragging,
): Modifier {
    if (!chipDrag.draggable(entry)) return this
    var bounds by remember { mutableStateOf(Rect.Zero) }
    // The gesture outlives recompositions, so it reports to the grid's latest cells.
    val current by rememberUpdatedState(chipDrag)
    return onGloballyPositioned { bounds = it.boundsInRoot() }.pointerInput(entry) {
        detectDragGestures(
            onDragStart = { at -> current.onStart(entry, bounds, at) },
            onDragEnd = { current.onEnd() },
            onDragCancel = { current.onCancel() },
            onDrag = { change, by ->
                change.consume()
                current.onMove(by)
            },
        )
    }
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
    chipDrag: ChipDragging,
    moving: Set<DayEntry>,
    chips: MutableMap<Pair<LocalDate, Long>, Rect>,
    slots: MutableMap<LocalDate, Offset>,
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
            .semantics { dayMarked = marked }
            .background(background)
            .border(0.5.dp, colors.outlineVariant)
            .padding(Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Box(
            Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (day.isToday) colors.primary else colors.primary.copy(alpha = 0f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${day.date.dayOfMonth}",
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
            WithTooltip(entry.label) {
                SpanBar(
                    entry.label.takeIf { entry.showsLabel },
                    ext.span(entry.span.kind),
                    starts = entry.starts,
                    ends = entry.ends,
                    modifier = Modifier.fillMaxWidth(),
                    selected = entry.span.eventId == selectedSpanId,
                    light = entry.light,
                    hatched = entry.hatched,
                    onClick = { onSelect(CalendarSelection.Span(entry)) },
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
                        .onGloballyPositioned { bounds -> entry.workout?.let { chips[entry.date to it.id] = bounds.boundsInRoot() } }
                        .dragToMove(entry, chipDrag),
                    compact = compact,
                    selected = entry == selectedEntry,
                    onClick = { onSelect(CalendarSelection.Entry(entry)) },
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
private fun WeekFigure(week: CalendarWeek) {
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

/**
 * A workout's date, zone and state, its profile and steps, its text behind a toggle (shown from the start when it has
 * no structured doc), planned against done, for a run its intervals.icu page (SPEC AC 109, 110), each of its accepted
 * [deviations] (move SPEC AC 114), then its [move].
 */
@Composable
private fun WorkoutDetail(
    entry: DayEntry,
    onClose: () -> Unit,
    deviations: List<AcceptedDeviation>,
    move: @Composable () -> Unit,
) {
    val units = LocalUnits.current
    val uriHandler = LocalUriHandler.current
    val doc = entry.workout?.doc
    var showText by remember(entry) { mutableStateOf(showsTextAtFirst(doc)) }
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap("${entry.date.format(Dates.weekdayDayMonth)} · ${entry.kindLabel}")
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            when (entry.state) {
                EntryState.COMPLETED -> Tag("Done", Tone.SUCCESS)
                EntryState.MISSED -> Tag("Missed", Tone.DANGER)
                EntryState.EXCUSED -> Tag("Excused")
                EntryState.PLANNED -> Tag(if (entry.notApplied) NOT_APPLIED else "Planned")
                EntryState.UNPLANNED -> Tag("Not in the plan")
                EntryState.NOTE -> Tag("Calendar note")
                EntryState.UNSHARED -> Tag("Not a run")
            }
            if (entry.fromAppliedPlan) Tag(FROM_APPLIED_PLAN)
            // Off target is a neutral tag led by a warning triangle, never a colour alone.
            entry.offTargetLabel(units)?.let { Tag(it, icon = AppIcons.Warning, iconTone = Tone.ATTENTION) }
        }
        val bars = profileBars(doc)
        if (bars.isNotEmpty()) WorkoutProfile(bars)
        val steps = stepRows(doc, units)
        if (steps.isNotEmpty()) Inset { steps.forEach { StepLine(it) } }
        entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
            AppButton(if (showText) "Hide workout text" else "Show workout text", { showText = !showText }, kind = ButtonKind.GHOST)
            if (showText) Text(text.trim(), style = DataStyles.text)
        }
        val rows = plannedAgainstDone(entry, units)
        if (rows.isNotEmpty()) {
            DataTable(
                listOf(
                    TableColumn("", weight = 1f),
                    TableColumn("Planned", CellKind.NUMERIC, 1f),
                    TableColumn("Done", CellKind.NUMERIC, 1f),
                ),
                rows,
                columnGap = 0.dp,
                headerGap = Spacing.s,
            )
        }
        if (entry.state == EntryState.MISSED) Muted("Not completed by the end of its day.")
        if (entry.state == EntryState.UNSHARED) Muted(UNSHARED_DETAIL)
        if (entry.state == EntryState.EXCUSED) Muted(EXCUSED_DETAIL)
        CalendarHolder.activityUrl(entry)?.let { url ->
            AppButton("Open in intervals.icu", { uriHandler.openUri(url) }, kind = ButtonKind.GHOST)
        }
        deviations.forEach { Muted(deviationLine(it)) }
        move()
    }
}

/** One step: its zone swatch, what it is and its pace. */
@Composable
private fun StepLine(step: StepRow) {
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

/**
 * A span's category, name, covered days, training availability with a Limited span's cap, and note (AC 22, 30), with
 * the [receipt] of its save; then, for a span event, Edit (not for one with sport limits, SPEC-3) and Delete, or its
 * delete confirmation, [removal], and for an away period "Manage in Settings", [onManageAway] (availability SPEC AC
 * 27, 31, 32, 44).
 */
@Composable
private fun SpanDetail(
    entry: SpanEntry,
    holder: CalendarHolder,
    removal: SpanRemoval?,
    receipt: String?,
    onManageAway: () -> Unit,
) {
    val span = entry.span
    val kind = span.kind
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap(kind.displayName, color = ext.span(kind))
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", holder::clearSelection, bordered = false)
        }
        Text(entry.dates, style = DataStyles.table)
        Text(entry.availability, style = DataStyles.table)
        entry.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        receipt?.let { Receipt(it, null) }
        Hairline()
        val sportLimits = !span.canTrainSports.isNullOrEmpty()
        when {
            kind == SpanKind.AWAY -> AppButton(MANAGE_IN_SETTINGS, onManageAway, kind = ButtonKind.GHOST)
            removal != null -> SpanRemovalSection(removal, holder.spans)
            else -> {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton("Edit", { holder.editSpan(span) }, enabled = !sportLimits)
                    AppButton("Delete", { holder.deleteSpan(span) }, kind = ButtonKind.DANGER)
                }
                if (sportLimits) Muted(AvailabilityService.SPORT_LIMITS)
            }
        }
    }
}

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
        listOf("Distance", entry.plannedDistanceM?.let(units::distanceWithUnit) ?: MISSING, run?.distance ?: MISSING)
            .takeIf { entry.plannedDistanceM != null || activity?.distanceM != null },
        listOf("Time", entry.plannedTimeSec?.let { formatDuration(it.roundToLong()) } ?: MISSING, doneTime)
            .takeIf { entry.plannedTimeSec != null || (activity?.elapsedTimeSec ?: activity?.movingTimeSec) != null },
        activity?.paceSecPerMi?.let { listOf("Pace", "", units.pace(it)) },
        run?.takeIf { it.heartRate != MISSING }?.let { listOf("Avg HR", "", it.heartRate) },
    )
}
