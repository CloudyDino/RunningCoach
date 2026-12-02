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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinSec
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Gap
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.components.entryColor
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.ext
import java.time.DayOfWeek
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToLong

private val MONTH_TITLE = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)
private val WEEK_LABEL = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val DETAIL_DATE = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)
private val DrawerWidth = 300.dp
private val WeekColumnWidth = 116.dp

/** Display name of a training zone. */
fun zoneName(zone: Zone): String =
    when (zone) {
        Zone.E -> "Easy"
        Zone.M -> "Marathon"
        Zone.SUB_T -> "Sub-threshold"
        Zone.T -> "Threshold"
        Zone.I -> "Interval"
        Zone.R -> "Repetition"
        Zone.STRIDE -> "Strides"
        Zone.HILL -> "Hills"
        Zone.REST -> "Rest"
    }

/** The month grid (Monday first) with week totals, plan folder choice and a workout detail panel. */
@Composable
fun CalendarScreen(holder: CalendarHolder) {
    val state by holder.state.collectAsState()
    val selected = state.selected
    val width = LocalWindowWidth.current
    val docked = width >= Breakpoints.DockedDrawer
    val month = state.month
    Box(Modifier.fillMaxHeight()) {
        Page(
            month?.format(MONTH_TITLE) ?: "Calendar",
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
            Legend(width >= Breakpoints.CalendarStrips)
            state.error?.let { ErrorText(it) }
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            Row(horizontalArrangement = Arrangement.spacedBy(Gap)) {
                MonthGridView(state.weeks, selected, Modifier.weight(1f), holder::select)
                if (docked) {
                    Box(Modifier.width(DrawerWidth)) {
                        selected?.let { WorkoutDetail(it, holder::clearSelection) } ?: Panel(Modifier.fillMaxWidth()) {
                            Cap("Workout")
                            Muted("Select a workout to see its steps and how it went.", small = false)
                        }
                    }
                }
            }
            if (state.weeks.isEmpty() && !state.loading) Muted("Nothing on the calendar for this month.")
        }
        if (!docked) {
            selected?.let { entry ->
                Box(Modifier.align(Alignment.TopEnd).padding(top = 72.dp, end = pagePadding()).width(DrawerWidth)) {
                    Surface(shape = MaterialTheme.shapes.large, shadowElevation = 16.dp, color = MaterialTheme.colorScheme.surface) {
                        WorkoutDetail(entry, holder::clearSelection)
                    }
                }
            }
        }
    }
}

@Composable
private fun Legend(showStates: Boolean) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R, Zone.STRIDE).forEach { LegendItem(zoneName(it), ext.zone(it)) }
        LegendItem("Race", ext.race)
        if (showStates) {
            Box(Modifier.width(12.dp))
            Muted("Tinted = done · outlined = planned · dashed = missed")
        }
    }
}

@Composable
private fun MonthGridView(
    weeks: List<CalendarWeek>,
    selected: DayEntry?,
    modifier: Modifier,
    onSelect: (DayEntry) -> Unit,
) {
    val width = LocalWindowWidth.current
    val strips = width < Breakpoints.CalendarStrips
    val compact = width < Breakpoints.CompactChips
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .clip(MaterialTheme.shapes.large)
            .border(1.dp, colors.outline, MaterialTheme.shapes.large)
            .background(colors.surface),
    ) {
        Row(Modifier.fillMaxWidth().background(ext.sidebar)) {
            DayOfWeek.entries.forEach { day ->
                Cap(day.getDisplayName(TextStyle.SHORT, Locale.UK), Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 9.dp))
            }
            if (!strips) Cap("Week", Modifier.width(WeekColumnWidth).padding(horizontal = 10.dp, vertical = 9.dp))
        }
        Hairline()
        weeks.forEach { week ->
            if (strips) {
                WeekStrip(week)
                Hairline()
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                week.days.forEach { day ->
                    DayCell(day, selected, compact, Modifier.weight(1f).fillMaxHeight(), onSelect)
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
    compact: Boolean,
    modifier: Modifier,
    onSelect: (DayEntry) -> Unit,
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
            .padding(5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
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
        day.entries.forEach { entry ->
            WorkoutChip(entry, compact = compact, selected = entry == selected, onClick = { onSelect(entry) })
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
            .background(
                ext.sidebar,
            ).border(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Cap(week.monday.format(WEEK_LABEL))
        WeekFigure(week)
        if (week.plannedDistanceM > 0) ThinBar((week.doneDistanceM / week.plannedDistanceM).toFloat(), ext.data1)
        if (week.missed > 0) Tag("${week.missed} missed", Tone.DANGER)
        if (week.planned > 0) Muted("${week.done} of ${week.planned} done")
        if (week.planned == 0 && week.doneDistanceM == 0.0) Muted("Rest week", color = ext.faint)
    }
}

@Composable
private fun WeekFigure(week: CalendarWeek) {
    val units = LocalUnits.current
    Row(verticalAlignment = Alignment.Bottom) {
        val done = week.doneDistanceM > 0 || week.plannedDistanceM == 0.0
        Text(
            units.distance(if (done) week.doneDistanceM else week.plannedDistanceM),
            style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
        )
        Text(
            if (done &&
                week.plannedDistanceM > 0
            ) {
                " / ${units.distance(week.plannedDistanceM)} ${units.distanceLabel}"
            } else if (done) {
                " ${units.distanceLabel}"
            } else {
                " ${units.distanceLabel} planned"
            },
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 1.dp),
        )
    }
}

@Composable
private fun WeekStrip(week: CalendarWeek) {
    Row(
        Modifier.fillMaxWidth().background(ext.sidebar).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Cap(week.monday.format(WEEK_LABEL))
        WeekFigure(week)
        if (week.plannedDistanceM >
            0
        ) {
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
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val zone =
                    if (entry.race) {
                        "Race"
                    } else {
                        entry.zone?.let(::zoneName) ?: when (entry.state) {
                            EntryState.UNPLANNED -> "Run"
                            EntryState.NOTE -> "Note"
                            else -> "Workout"
                        }
                    }
                Cap("${entry.date.format(DETAIL_DATE)} · $zone", color = entryColor(entry))
                Text(entry.title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp))
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when (entry.state) {
                EntryState.COMPLETED -> Tag("Done", Tone.SUCCESS)
                EntryState.MISSED -> Tag("Missed", Tone.DANGER)
                EntryState.PLANNED -> Tag("Planned", Tone.PRIMARY)
                EntryState.UNPLANNED -> Tag("Not in the plan")
                EntryState.NOTE -> Tag("Calendar note")
            }
        }
        entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
            Text(text.trim(), style = DataStyle.copy(fontSize = 12.sp, lineHeight = 19.sp))
        }
        val activity = entry.activity
        val rows =
            listOfNotNull(
                Triple(
                    "Distance",
                    entry.plannedDistanceM?.let(units::distanceWithUnit) ?: "–",
                    activity?.distanceM?.let(units::distanceWithUnit) ?: "–",
                ).takeIf { entry.plannedDistanceM != null || activity?.distanceM != null },
                Triple(
                    "Time",
                    entry.plannedTimeSec?.let { formatMinSec(it.roundToLong()) } ?: "–",
                    activity?.movingTimeSec?.let { formatMinSec(it.toLong()) } ?: "–",
                ).takeIf { entry.plannedTimeSec != null || activity?.movingTimeSec != null },
                activity?.takeIf { it.distanceM != null && it.distanceM > 0 && it.movingTimeSec != null }?.let {
                    Triple("Pace", "", units.pace(it.movingTimeSec!! / (it.distanceM!! / METERS_PER_MILE)))
                },
                activity?.averageHeartrate?.let { Triple("Avg HR", "", "${it.roundToLong()} bpm") },
            )
        if (rows.isNotEmpty()) {
            Column {
                DetailRow("", "Planned", "Done", header = true)
                Hairline(Modifier.padding(top = 6.dp))
                rows.forEach { (label, planned, done) ->
                    DetailRow(label, planned, done, header = false)
                    Hairline()
                }
            }
        }
        if (entry.state == EntryState.MISSED) Muted("Not completed by the end of its day.")
    }
}

@Composable
private fun DetailRow(
    label: String,
    planned: String,
    done: String,
    header: Boolean,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = if (header) 0.dp else 7.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        listOf(planned, done).forEach { text ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (header) Cap(text) else Text(text, style = DataStyle.copy(fontSize = 13.sp))
            }
        }
    }
}
