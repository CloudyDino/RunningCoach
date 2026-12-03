package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinSec
import com.runningcoach.domain.paceSecPerMi
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.SpanBar
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.detailTitle
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.weekFigure
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToLong

private val DrawerWidth = 300.dp
private val WeekColumnWidth = 116.dp

/** How far below the page top the overlaid detail opens, clear of the header. */
private val DrawerTop = 72.dp

/** How strongly a planned workout on a sick or injured day shows (AC 28). */
private const val DE_EMPHASISED_ALPHA = 0.4f

/** The zones the legend explains, in order. */
private val LEGEND_ZONES = listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R, Zone.STRIDE)

/** The month grid (Monday first) with week totals, plan folder choice and a workout detail panel. */
@Composable
fun CalendarScreen(holder: CalendarHolder) {
    val state by holder.state.collectAsState()
    val selected = state.selected
    val selectedSpan = state.selectedSpan
    val width = LocalWindowWidth.current
    // From the Wide width the detail docks beside the grid; below it, it overlays the grid.
    val docked = width >= Breakpoints.Wide
    val month = state.month
    Box(Modifier.fillMaxHeight()) {
        Page(
            month?.format(Dates.monthYear) ?: "Calendar",
            loading = state.loading,
            actions = {
                IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading)
                IconAction(AppIcons.ChevronLeft, "Previous month", { holder.stepMonth(-1) })
                IconAction(AppIcons.ChevronRight, "Next month", { holder.stepMonth(1) })
                AppButton("Today", { holder.showToday() })
                if (state.folders.isNotEmpty()) {
                    val folder = state.folders.firstOrNull { it.id == state.selectedFolderId }
                    Dropdown<FolderSnapshot?>(
                        state.folders,
                        folder,
                        { f -> f?.let { if (it.id == state.appliedPlanId) "${it.name} · applied" else it.name } ?: "No plan" },
                        { f -> f?.let { holder.selectFolder(it.id) } },
                        Modifier.widthIn(max = 340.dp),
                        prefix = "Plan",
                    )
                }
            },
        ) {
            // From the Medium width the legend also explains the chip states.
            Legend(width >= Breakpoints.Medium)
            state.error?.let { ErrorText(it) }
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                MonthGridView(state.weeks, selected, selectedSpan, Modifier.weight(1f), holder::select, holder::selectSpan)
                if (docked) {
                    Box(Modifier.width(DrawerWidth)) {
                        if (selected == null && selectedSpan == null) {
                            Panel(Modifier.fillMaxWidth()) {
                                Cap("Workout")
                                Muted("Select a workout to see its steps and how it went.", small = false)
                            }
                        } else {
                            Detail(selected, selectedSpan, holder::clearSelection)
                        }
                    }
                }
            }
            if (state.weeks.isEmpty() && !state.loading) Muted("Nothing on the calendar for this month.")
        }
        if (!docked && (selected != null || selectedSpan != null)) {
            Box(Modifier.align(Alignment.TopEnd).padding(top = DrawerTop, end = pagePadding()).width(DrawerWidth)) {
                Surface(shape = MaterialTheme.shapes.large, shadowElevation = 16.dp, color = MaterialTheme.colorScheme.surface) {
                    Detail(selected, selectedSpan, holder::clearSelection)
                }
            }
        }
    }
}

@Composable
private fun Legend(showStates: Boolean) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xl), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        LEGEND_ZONES.forEach { LegendItem(it.displayName, ext.zone(it)) }
        LegendItem("Race", ext.race)
        if (showStates) {
            Box(Modifier.width(Spacing.l))
            Muted("Tinted = done · outlined = planned · dashed = missed")
        }
    }
}

/** The open span's detail, else the open workout's. */
@Composable
private fun Detail(
    selected: DayEntry?,
    selectedSpan: SpanEntry?,
    onClose: () -> Unit,
) {
    if (selectedSpan != null) {
        SpanDetail(selectedSpan, onClose)
    } else if (selected != null) {
        WorkoutDetail(selected, onClose)
    }
}

@Composable
private fun MonthGridView(
    weeks: List<CalendarWeek>,
    selected: DayEntry?,
    selectedSpan: SpanEntry?,
    modifier: Modifier,
    onSelect: (DayEntry) -> Unit,
    onSelectSpan: (SpanEntry) -> Unit,
) {
    val width = LocalWindowWidth.current
    // Below the Medium width the week column becomes a strip above each week; below Compact chips show their title only.
    val strips = width < Breakpoints.Medium
    val compact = width < Breakpoints.Compact
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .clip(MaterialTheme.shapes.large)
            .border(1.dp, colors.outline, MaterialTheme.shapes.large)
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
                    DayCell(day, selected, selectedSpan, compact, Modifier.weight(1f).fillMaxHeight(), onSelect, onSelectSpan)
                }
                if (!strips) WeekSummary(week, Modifier.width(WeekColumnWidth).fillMaxHeight())
            }
            Hairline()
        }
    }
}

@Composable
private fun DayCell(
    day: CalendarDay,
    selected: DayEntry?,
    selectedSpan: SpanEntry?,
    compact: Boolean,
    modifier: Modifier,
    onSelect: (DayEntry) -> Unit,
    onSelectSpan: (SpanEntry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background =
        when {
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
        day.spans.forEach { entry ->
            val span = entry.span
            SpanBar(
                // Named where it starts and at the start of each week row it continues into.
                entry.label.takeIf { day.date == span.first || day.date.dayOfWeek == DayOfWeek.MONDAY },
                ext.span(span.kind),
                starts = day.date == span.first,
                ends = day.date == span.last,
                modifier = Modifier.fillMaxWidth(),
                selected = span.eventId == selectedSpan?.span?.eventId,
                onClick = { onSelectSpan(entry) },
            )
        }
        day.entries.forEach { entry ->
            EntryChip(
                entry,
                Modifier.fillMaxWidth().alpha(if (entry.deEmphasised) DE_EMPHASISED_ALPHA else 1f),
                compact = compact,
                selected = entry == selected,
                onClick = { onSelect(entry) },
            )
        }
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
        if (week.missed > 0) Tag("${week.missed} missed", Tone.DANGER)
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
        if (week.missed > 0) Tag("${week.missed} missed", Tone.DANGER)
    }
}

/** A workout's date, zone, state, steps, and planned against done. */
@Composable
private fun WorkoutDetail(
    entry: DayEntry,
    onClose: () -> Unit,
) {
    val units = LocalUnits.current
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap("${entry.date.format(Dates.weekdayDayMonth)} · ${entry.kindLabel}", color = entryColor(entry))
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            when (entry.state) {
                EntryState.COMPLETED -> Tag("Done", Tone.SUCCESS)
                EntryState.MISSED -> Tag("Missed", Tone.DANGER)
                EntryState.PLANNED -> Tag("Planned", Tone.PRIMARY)
                EntryState.UNPLANNED -> Tag("Not in the plan")
                EntryState.NOTE -> Tag("Calendar note")
            }
        }
        entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
            Text(text.trim(), style = DataStyles.text)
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
    }
}

/** A span's category, name, covered days and note (AC 30). */
@Composable
private fun SpanDetail(
    entry: SpanEntry,
    onClose: () -> Unit,
) {
    val span = entry.span
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap(span.kind.displayName, color = ext.span(span.kind))
                Text(span.name.ifBlank { span.kind.displayName }, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Text(entry.dates, style = DataStyles.table)
        span.note?.takeIf { it.isNotBlank() }?.let { Text(it.trim(), style = MaterialTheme.typography.bodyMedium) }
    }
}

/** The detail table's rows: label, planned, done; a row only for figures one side has. */
internal fun plannedAgainstDone(
    entry: DayEntry,
    units: Units,
): List<List<String>> {
    val run = entry.activity?.let { runCells(it, units) }
    val activity = entry.activity
    return listOfNotNull(
        listOf("Distance", entry.plannedDistanceM?.let(units::distanceWithUnit) ?: MISSING, run?.distance ?: MISSING)
            .takeIf { entry.plannedDistanceM != null || activity?.distanceM != null },
        listOf("Time", entry.plannedTimeSec?.let { formatMinSec(it.roundToLong()) } ?: MISSING, run?.time ?: MISSING)
            .takeIf { entry.plannedTimeSec != null || activity?.movingTimeSec != null },
        activity?.paceSecPerMi?.let { listOf("Pace", "", units.pace(it)) },
        run?.takeIf { it.heartRate != MISSING }?.let { listOf("Avg HR", "", it.heartRate) },
    )
}
