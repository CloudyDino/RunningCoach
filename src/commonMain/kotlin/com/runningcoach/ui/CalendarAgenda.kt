package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.round
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.AgendaSize
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Elevation
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.SPAN_TINT_ALPHA
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.Strokes
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.format.DayOfWeekNames

/**
 * One row of the phone Calendar's agenda (PLAN phase 4): a span's tinted row, or a day. A span's row stands before the
 * first of its days each week shows, as the month grid labels its bar on its first day and at the start of each week.
 */
internal sealed interface AgendaRow {
    /** [entry], the span's piece on the day its row stands before. */
    data class Span(
        val entry: SpanEntry,
    ) : AgendaRow

    /**
     * A day with its workouts, runs and notes. With none it is [empty]; that is a [rest] day in a week with something
     * planned, else a day with nothing to say.
     */
    data class Day(
        val day: CalendarDay,
        val rest: Boolean,
    ) : AgendaRow {
        val empty: Boolean get() = day.entries.isEmpty()
    }
}

/** A week of the agenda: the grid's [week] with its totals, then its [rows]; [today] when it holds today. */
internal data class AgendaWeek(
    val week: CalendarWeek,
    val rows: List<AgendaRow>,
) {
    val first: LocalDate get() = week.days.first().date

    val last: LocalDate get() = week.days.last().date

    val today: Boolean get() = week.days.any { it.isToday }
}

/**
 * The month grid's [weeks] as the phone agenda lists them, day by day: each week's days in order, each led by the rows of
 * the spans whose label the grid shows on it ([SpanEntry.showsLabel]), an empty day a rest day when its week plans any
 * workout.
 */
internal fun agendaWeeks(weeks: List<CalendarWeek>): List<AgendaWeek> =
    weeks.map { week ->
        AgendaWeek(
            week,
            week.days.flatMap { day ->
                day.spans.filter { it.showsLabel }.map { AgendaRow.Span(it) } +
                    AgendaRow.Day(day, rest = day.entries.isEmpty() && week.planned > 0)
            },
        )
    }

/** [first] through [last] in short: `12 Dec`, `12–15 Dec`, or across months `30 Nov – 2 Dec`. */
internal fun agendaRange(
    first: LocalDate,
    last: LocalDate,
): String =
    when {
        first == last -> first.format(Dates.dayMonth)
        first.year == last.year && first.month == last.month -> "${first.day}–${last.format(Dates.dayMonth)}"
        else -> "${first.format(Dates.dayMonth)} – ${last.format(Dates.dayMonth)}"
    }

/** How strongly today's row is tinted, as the grid tints today's cell. */
private const val TODAY_ALPHA = 0.07f

/** How strongly a done workout's card is tinted, and a planned one's outline drawn, as the grid's chips. */
private const val DONE_ALPHA = 0.16f
private const val PLANNED_ALPHA = 0.6f
private const val MISSED_DOT_ALPHA = 0.45f

/** A missed workout's dashed outline: dash and gap, in px. */
private val MISSED_DASH = floatArrayOf(6f, 4f)

/**
 * The phone Calendar (PLAN phase 4, mockup 2A): the month's [weeks] as a list, each week's header with its distance done
 * against planned, then its days. A workout's card opens it through [onSelect], as a span's row does. On empty day space
 * [dayGestures] takes a tap or, after a long press, a drag across days, whose days are [marked]; a card [draggable]
 * says may move lifts after a long press and goes to [onDrop] with the day it is let go on. Each change of
 * [scrollToToday] brings today's week to the top of the page, unless it is the first.
 */
@Composable
internal fun CalendarAgenda(
    weeks: List<CalendarWeek>,
    selection: CalendarSelection?,
    modifier: Modifier,
    onSelect: (CalendarSelection) -> Unit,
    draggable: (DayEntry) -> Boolean,
    marked: ClosedRange<LocalDate>?,
    dayGestures: DayGestures,
    scrollToToday: Int,
    selectionEnabled: Boolean = true,
    onDrop: (DayEntry, LocalDate?) -> Unit,
) {
    val agenda = remember(weeks) { agendaWeeks(weeks) }
    val rows = remember(weeks) { mutableStateMapOf<LocalDate, Rect>() }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var drag by remember(weeks) { mutableStateOf<ChipDrag?>(null) }
    val target = drag?.let { dropTarget(rows, it.point) }
    val todayWeek = remember { BringIntoViewRequester() }
    val windowHeight = with(LocalDensity.current) { LocalWindowSize.current.height.toPx() }
    LaunchedEffect(scrollToToday) {
        if (scrollToToday == 0 || agenda.indexOfFirst { it.today } < 1) return@LaunchedEffect
        withFrameNanos { }
        // A window-tall area from the week's header puts the header at the top of the page.
        todayWeek.bringIntoView(Rect(0f, 0f, 1f, windowHeight))
    }
    val chipDrag =
        ChipDragging(
            draggable,
            onStart = { entry, bounds, at -> drag = ChipDrag.start(entry, bounds, at) },
            onMove = { by -> drag = drag?.movedBy(by) },
            onEnd = {
                drag?.let { onDrop(it.entry, dropTarget(rows, it.point)) }
                drag = null
            },
            onCancel = { drag = null },
        )
    Box(
        modifier
            // Unclipped, so a list scrolled partly out of view still finds the day under a point.
            .onGloballyPositioned { origin = it.positionInRoot() }
            .onEmptyDays({ point -> dropTarget(rows, origin + point) }, dayGestures),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            agenda.forEach { week ->
                AgendaWeekHeader(week, if (week.today) Modifier.bringIntoViewRequester(todayWeek) else Modifier)
                week.rows.forEach { row ->
                    when (row) {
                        is AgendaRow.Span ->
                            AgendaSpanRow(
                                row.entry,
                                (selection as? CalendarSelection.Span)?.entry?.span?.eventId == row.entry.span.eventId,
                                selectionEnabled,
                            ) {
                                onSelect(CalendarSelection.Span(row.entry))
                            }
                        is AgendaRow.Day ->
                            AgendaDayRow(
                                row,
                                (selection as? CalendarSelection.Entry)?.entry,
                                highlighted = row.day.date == target || marked?.contains(row.day.date) == true,
                                marked = marked?.contains(row.day.date) == true,
                                onMarkTimeOff = dayGestures.onClick,
                                moving = drag?.entry,
                                modifier = Modifier.onGloballyPositioned { rows[row.day.date] = it.boundsInRoot() },
                                chipDrag = chipDrag,
                                onSelect = onSelect,
                                selectionEnabled = selectionEnabled,
                            )
                    }
                }
            }
        }
        drag?.let { lifted ->
            val size = with(LocalDensity.current) { lifted.bounds.size.toDpSize() }
            Box(
                Modifier
                    .offset { (lifted.topLeft - origin).round() }
                    .size(size)
                    .shadow(Elevation.lifted, MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.medium),
            ) {
                AgendaCard(lifted.entry, Modifier.fillMaxWidth())
            }
        }
    }
}

/** A week's header: its days, its distance done against planned and the bar between, then how its workouts went. */
@Composable
private fun AgendaWeekHeader(
    week: AgendaWeek,
    modifier: Modifier,
) {
    val totals = week.week
    Row(
        modifier
            .fillMaxWidth()
            .padding(top = Spacing.m)
            .clip(MaterialTheme.shapes.medium)
            .background(ext.sidebar)
            .padding(horizontal = Spacing.ml, vertical = Spacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
    ) {
        Cap(agendaRange(week.first, week.last))
        WeekFigure(totals)
        Box(Modifier.weight(1f)) {
            if (totals.plannedDistanceM > 0) ThinBar((totals.doneDistanceM / totals.plannedDistanceM).toFloat(), ext.data1)
        }
        when {
            totals.missed > 0 -> Tag("${totals.missed} missed")
            totals.planned > 0 -> Muted("${totals.done} of ${totals.planned}", maxLines = 1)
            totals.doneDistanceM == 0.0 -> Muted("Rest week", color = ext.faint, maxLines = 1)
        }
    }
}

/** A span's row, tinted in its colour as its bar on the grid: what it is, and the days it covers. */
@Composable
private fun AgendaSpanRow(
    entry: SpanEntry,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val color = ext.span(entry.span.kind)
    val shape = MaterialTheme.shapes.medium
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AgendaSize.row)
            .clip(shape)
            .background(color.copy(alpha = if (entry.light) ext.spanLightAlpha else SPAN_TINT_ALPHA))
            .then(if (selected) Modifier.border(AgendaSize.selected, MaterialTheme.colorScheme.primary, shape) else Modifier)
            .clickable(role = Role.Button, enabled = enabled, onClick = onClick)
            .semantics {
                contentDescription = spanSpokenLabel(entry, selected)
                this.selected = selected
            }.padding(horizontal = Spacing.l, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        ZoneDot(color, AgendaSize.dot)
        Text(
            entry.label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(agendaRange(entry.span.first, entry.span.last), style = DataStyles.small, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(AppIcons.ChevronRight, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * A day's row: its weekday and date, today's in a disc, then its cards, "Rest", or nothing. A span covering it tints its
 * start; [highlighted] tints the whole row, as a drag marks it ([marked]) or would drop a workout there. Its date is the
 * keyboard's way to [onMarkTimeOff] ([markTimeOff]).
 */
@Composable
private fun AgendaDayRow(
    row: AgendaRow.Day,
    selected: DayEntry?,
    highlighted: Boolean,
    marked: Boolean,
    onMarkTimeOff: (LocalDate) -> Unit,
    moving: DayEntry?,
    modifier: Modifier,
    chipDrag: ChipDragging,
    onSelect: (CalendarSelection) -> Unit,
    selectionEnabled: Boolean,
) {
    val day = row.day
    val colors = MaterialTheme.colorScheme
    val stripe = day.spans.firstOrNull()?.let { ext.span(it.span.kind).copy(alpha = if (it.light) ext.spanLightAlpha else 1f) }
    val background =
        when {
            highlighted -> colors.primary.copy(alpha = DROP_TARGET_ALPHA)
            day.isToday -> colors.primary.copy(alpha = TODAY_ALPHA)
            else -> colors.primary.copy(alpha = 0f)
        }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = AgendaSize.row)
            .clip(MaterialTheme.shapes.medium)
            .background(background)
            .drawBehind { stripe?.let { drawRect(it, size = Size(AgendaSize.spanStripe.toPx(), size.height)) } }
            .padding(vertical = Spacing.xs),
        verticalAlignment = if (row.empty) Alignment.CenterVertically else Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        AgendaDate(day, marked, onMarkTimeOff, selectionEnabled)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            if (row.rest) Muted("Rest", small = false)
            day.entries.forEach { entry ->
                val alpha =
                    when {
                        entry == moving -> MOVING_ALPHA
                        entry.deEmphasised -> DE_EMPHASISED_ALPHA
                        else -> 1f
                    }
                AgendaCard(
                    entry,
                    Modifier
                        .fillMaxWidth()
                        .alpha(alpha)
                        .semantics { set(ChipAlpha, alpha) }
                        .dragToMove(entry, chipDrag)
                        .focusesDetailFromKeyboard(entry),
                    selected = entry == selected,
                    moving = entry == moving,
                    onClick = { onSelect(CalendarSelection.Entry(entry)) },
                    enabled = selectionEnabled,
                )
            }
        }
    }
}

/** A day's weekday over its date, the date in a disc today and faint outside the month; the date [markTimeOff]. */
@Composable
private fun AgendaDate(
    day: CalendarDay,
    marked: Boolean,
    onMarkTimeOff: (LocalDate) -> Unit,
    enabled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    // The whole column is the control, a full touch target for assistive technology; the disc alone is too small.
    Column(
        Modifier.markTimeOff(day, marked, onMarkTimeOff, MaterialTheme.shapes.small, enabled).width(AgendaSize.dateColumn),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Cap(
            DayOfWeekNames.ENGLISH_ABBREVIATED.names[day.date.dayOfWeek.ordinal],
            color = if (day.isToday) colors.primary else colors.onSurfaceVariant,
        )
        Box(
            Modifier
                .size(AgendaSize.today)
                .clip(CircleShape)
                .background(if (day.isToday) colors.primary else colors.primary.copy(alpha = 0f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${day.date.day}",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = if (day.isToday) FontWeight.SemiBold else FontWeight.Normal),
                color =
                    when {
                        day.isToday -> colors.onPrimary
                        day.inMonth -> colors.onSurface
                        else -> ext.faint
                    },
            )
        }
    }
}

/**
 * [entry] as an agenda card, drawn as its chip on the grid is (tinted done, outlined planned, dashed missed): its zone,
 * title, what kind it is, an off-target triangle, its distance or time, and a done check. A clickable card reads as
 * [spokenLabel], [moving] or not, and says whether it is [selected].
 */
@Composable
private fun AgendaCard(
    entry: DayEntry,
    modifier: Modifier,
    selected: Boolean = false,
    moving: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    val units = LocalUnits.current
    val colors = MaterialTheme.colorScheme
    val color = entryColor(entry)
    val look = entry.look
    val missed = look == ChipLook.MISSED
    val shape = MaterialTheme.shapes.medium
    val dashed = colors.outline
    val fill =
        when (look) {
            ChipLook.DONE -> Modifier.background(color.copy(alpha = DONE_ALPHA))
            ChipLook.PLANNED -> Modifier.border(Strokes.hairline, color.copy(alpha = PLANNED_ALPHA), shape)
            ChipLook.MISSED ->
                Modifier.drawBehind {
                    drawRoundRect(
                        dashed,
                        cornerRadius = CornerRadius(Spacing.m.toPx()),
                        style = Stroke(Strokes.hairline.toPx(), pathEffect = PathEffect.dashPathEffect(MISSED_DASH)),
                    )
                }
        }
    val offTarget = entry.offTargetLabel(units)
    val detail =
        listOfNotNull(
            entry.kindLabel,
            "missed".takeIf { missed },
            EXCUSED.takeIf { entry.state == EntryState.EXCUSED },
            NOT_APPLIED.takeIf { entry.notApplied },
            offTarget,
        ).joinToString(" · ")
    // The figure alone; a plan not applied says so in the line under the title.
    val figure = entry.copy(notApplied = false).chipMeta(units, singleLine = true)
    val done = look == ChipLook.DONE
    // Read as one: "Easy 8 km, Wed 9 Dec, Easy, 8.0 km, done, off target, 3 s/km slow".
    val description = entry.spokenLabel(units, moving, selected)
    Row(
        modifier
            .heightIn(min = AgendaSize.row)
            .clip(shape)
            .then(fill)
            .then(if (selected) Modifier.border(AgendaSize.selected, colors.primary, shape) else Modifier)
            .then(
                if (onClick != null) {
                    Modifier.clickable(role = Role.Button, enabled = enabled, onClick = onClick).semantics {
                        contentDescription = description
                        this.selected = selected
                    }
                } else {
                    Modifier
                },
            ).padding(horizontal = AgendaSize.cardPadding, vertical = Spacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.ml),
    ) {
        ZoneDot(if (missed) color.copy(alpha = MISSED_DOT_ALPHA) else color, AgendaSize.dot)
        Column(Modifier.weight(1f)) {
            Text(
                entry.title,
                style = MaterialTheme.typography.titleSmall.copy(textDecoration = if (missed) TextDecoration.LineThrough else null),
                color = if (missed) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                style = DataStyles.small,
                color = if (offTarget != null) ext.attentionText else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        offTarget?.let { Icon(AppIcons.Warning, null, Modifier.size(IconSize.inline), tint = ext.attentionText) }
        figure?.let { Text(it, style = DataStyles.table, color = colors.onSurfaceVariant, maxLines = 1) }
        if (done) Icon(AppIcons.Check, null, Modifier.size(AgendaSize.check), tint = color)
    }
}

/**
 * The bar pinned under the agenda once a long press and a drag chose [range]: its days, then Mark away and Injury, which
 * open the time-off editor on them as a Holiday or an Injured entry, and Cancel.
 */
@Composable
internal fun AgendaRangeBar(
    range: ClosedRange<LocalDate>,
    onAway: () -> Unit,
    onInjury: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Hairline(color = MaterialTheme.colorScheme.outline)
        Column(
            Modifier.padding(horizontal = PhoneSpacing.page, vertical = Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rangeBarLabel(range), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                AppButton("Cancel", onCancel, kind = ButtonKind.GHOST)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(MARK_AWAY, onAway, Modifier.weight(1f), kind = ButtonKind.PRIMARY)
                AppButton(MARK_INJURY, onInjury, Modifier.weight(1f))
            }
        }
    }
}

/** The range bar's line: its days and how many, as `12–15 Dec · 4 days`. */
internal fun rangeBarLabel(range: ClosedRange<LocalDate>): String {
    val days = range.start.daysTo(range.endInclusive) + 1
    return "${agendaRange(range.start, range.endInclusive)} · $days ${if (days == 1L) "day" else "days"}"
}

internal const val MARK_AWAY = "Mark away"
internal const val MARK_INJURY = "Injury"
