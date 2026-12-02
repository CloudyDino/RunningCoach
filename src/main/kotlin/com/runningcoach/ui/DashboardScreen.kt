package com.runningcoach.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.runningcoach.app.suggestionTitle
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Panes
import com.runningcoach.ui.components.Sparkline
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.figure
import com.runningcoach.ui.theme.headlineUnit

/** Zones the paces card lists, in order, when the plan has a band for them. */
private val PACE_ZONES = listOf(Zone.E, Zone.M, Zone.SUB_T, Zone.T, Zone.I, Zone.R)

/** One headline figure and sentence, the weekly chart, today's workout, wellness, recent runs, paces and the week ahead. */
@Composable
fun DashboardScreen(
    holder: DashboardHolder,
    suggestions: SuggestionsHolder,
    connect: ConnectHolder,
    onNavigate: (AppTab) -> Unit,
) {
    val state by holder.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    val names by connect.state.collectAsState()
    val session = names.session
    val selected = session?.selectedAthleteId?.collectAsState()?.value
    // Below the Expanded width the two-column card rows stack.
    val stack = LocalWindowWidth.current < Breakpoints.Expanded
    val context = listOfNotNull(selected?.let(names::nameOf), state.plan?.planName).joinToString(" · ")
    Page(
        "Dashboard",
        context = context,
        loading = state.loading,
        actions = { IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading) },
    ) {
        state.error?.let { ErrorText(it) }
        Split(stack, 4f, 7f, { Headline(state) }, { VolumeCard(state) })
        Split(stack, 7f, 5f, { TodayCard(state) }, { SuggestionsPreview(suggestionsState, onNavigate) })
        WellnessTiles(wellnessSummaries(state.wellness), stack)
        Split(stack, 7f, 5f, { RecentRuns(state.recent) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PacesCard(state.plan)
                NextDays(state)
            }
        })
        Hairline()
        Muted(
            "Distances, times, heart rate, HRV, resting heart rate and sleep are intervals.icu's own figures. Weekly totals " +
                "count runs of type Run, Trail Run and Virtual Run. Paces come from the applied plan's labelled steps; " +
                "baselines are $BASELINE_DAYS-day means.",
        )
    }
}

@Composable
private fun Headline(state: DashboardState) {
    val units = LocalUnits.current
    val thisWeek = state.weeks.lastOrNull()
    val previous = state.weeks.dropLast(1)
    Column(Modifier.fillMaxWidth().padding(vertical = Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
        val monday = thisWeek?.weekStart
        Cap(
            if (monday != null) {
                "This week · ${monday.format(Dates.dayMonth)} – ${monday.plusDays(6).format(Dates.dayMonthYear)}"
            } else {
                "This week"
            },
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                thisWeek?.let { units.distance(it.distanceM) } ?: MISSING,
                style = MaterialTheme.typography.displayLarge,
                color = ext.figure,
            )
            Text(
                " ${units.distanceLabel}",
                style = MaterialTheme.typography.headlineUnit,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = Spacing.m),
            )
        }
        Text(state.weekProgress.sentence(units), style = MaterialTheme.typography.headlineSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.wide), verticalArrangement = Arrangement.spacedBy(Spacing.ml)) {
            previous.lastOrNull()?.let { MiniFigure("Last week", units.distance(it.distanceM), units.distanceLabel) }
            state.previousWeeksAverageM?.let { MiniFigure("${previous.size}-wk avg", units.distance(it), units.distanceLabel) }
            MiniFigure("Runs", "${state.weeks.sumOf { it.runCount }}", "in ${state.weeks.size} wk")
        }
    }
}

@Composable
private fun VolumeCard(state: DashboardState) {
    val chart = state.volumeChart(LocalUnits.current)
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        PanelHeader(
            "Running distance by week",
            if (chart.first != null && chart.last != null) {
                "${chart.first.format(Dates.dayMonth)} – ${chart.last.format(Dates.dayMonthYear)}" +
                    if (chart.weeksAhead > 0) " · ${chart.weeksAhead} weeks planned" else ""
            } else {
                null
            },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xxl)) {
            LegendItem("Completed", ext.barPast)
            LegendItem("This week", ext.barNow)
            if (chart.weeksAhead > 0) LegendItem("Planned", MaterialTheme.colorScheme.onSurfaceVariant, dashed = true)
        }
        if (chart.bars.isEmpty()) {
            Muted("No runs in the last 12 weeks.")
        } else {
            BarChart(chart.bars, ::wholeNumber)
        }
    }
}

@Composable
private fun TodayCard(state: DashboardState) {
    val units = LocalUnits.current
    val today = state.today
    val next = state.plan?.upcoming?.firstOrNull { today != null && it.date > today }
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        Cap(if (today != null) "Today · ${today.format(Dates.weekdayDayMonth)}" else "Today")
        when (state.todayView) {
            TodayView.WORKOUTS ->
                state.todaysWorkouts.forEach { entry ->
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                        Text(entry.title, Modifier.weight(1f), style = MaterialTheme.typography.figure)
                        Column(horizontalAlignment = Alignment.End) {
                            entry.plannedDistanceM?.let { Text(units.distanceWithUnit(it), style = DataStyles.figure) }
                            if (entry.state == EntryState.COMPLETED) Tag("Done", Tone.SUCCESS)
                        }
                    }
                    entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
                        Text(
                            text.trim(),
                            Modifier.fillMaxWidth().padding(top = Spacing.xxs),
                            style = DataStyles.reading,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            TodayView.UNAVAILABLE ->
                Muted("The plan's details could not be read from intervals.icu. Refresh to try again.", small = false)
            TodayView.LOADING -> Muted("Reading the plan…", small = false)
            TodayView.NOTHING -> Unit
            TodayView.NO_PLAN -> Muted("No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.", small = false)
            TodayView.REST -> Text("Rest day", style = MaterialTheme.typography.titleLarge)
        }
        next?.let { Muted("Next: ${it.date.format(Dates.weekdayDay)} · ${it.title}") }
    }
}

@Composable
private fun SuggestionsPreview(
    state: SuggestionsState,
    onNavigate: (AppTab) -> Unit,
) {
    val list = state.context?.suggestions.orEmpty()
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        PanelHeader("Suggestions") {
            if (list.isNotEmpty()) Tag("${list.size}")
            AppButton("Review all", { onNavigate(AppTab.SUGGESTIONS) }, kind = ButtonKind.GHOST)
        }
        when {
            state.loading -> Muted("Analysing the plan…")
            list.isEmpty() -> Muted("Nothing to change right now.", small = false)
            else ->
                list.take(2).forEach { s ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onNavigate(AppTab.SUGGESTIONS) }
                            .padding(vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                suggestionTitle(s),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Muted(if (s.writable) "${s.ruleId} · actionable" else "${s.ruleId} · advisory", small = true)
                        }
                        Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
        }
    }
}

@Composable
private fun WellnessTiles(
    tiles: List<WellnessSummary>,
    stack: Boolean,
) {
    if (tiles.isEmpty()) return
    val colors = listOf(ext.data1, ext.data2, ext.data3)
    // Tiles stack only below the Compact width; between Compact and Expanded they stay side by side.
    Panes(stack && LocalWindowWidth.current < Breakpoints.Compact, tiles.map { 1f }) { i, m ->
        WellnessTile(tiles[i], colors[i % colors.size], m)
    }
}

@Composable
private fun WellnessTile(
    tile: WellnessSummary,
    color: Color,
    modifier: Modifier,
) {
    Panel(modifier) {
        PanelHeader(tile.field.title, "Last $SPARK_DAYS days")
        Text(tile.field.format(tile.last), style = MaterialTheme.typography.headlineMedium)
        val change = tile.changeText
        if (tile.baseline != null && change != null) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = if (tile.improving == true) ext.success else ext.attention)) { append(change) }
                    append(" vs ${tile.field.format(tile.baseline)} baseline")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Sparkline(tile.spark.map { it.second }, color)
        Row {
            Muted(
                tile.spark
                    .first()
                    .first
                    .format(Dates.dayMonth),
                Modifier.weight(1f),
            )
            Muted(tile.lastDate.format(Dates.dayMonth))
        }
    }
}

@Composable
private fun RecentRuns(recent: List<RunActivity>) {
    val units = LocalUnits.current
    val runs = recent.take(RECENT_RUNS)
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        PanelHeader(
            "Recent runs",
            runs.takeIf { it.isNotEmpty() }?.let {
                "Last ${it.size} · ${it.last().startDateLocal.format(
                    Dates.dayMonth,
                )} – ${it.first().startDateLocal.format(Dates.dayMonthYear)}"
            },
        )
        if (runs.isEmpty()) {
            Muted("No runs in the last 12 weeks.")
            return@Panel
        }
        // Below the Medium width the heart-rate column is dropped.
        val withHeartRate = LocalWindowWidth.current >= Breakpoints.Medium
        val columns =
            listOfNotNull(
                TableColumn("Date", CellKind.LABEL, 0.9f),
                TableColumn("Run", CellKind.TEXT, 2.4f),
                TableColumn("Distance", CellKind.NUMERIC, 1.1f),
                TableColumn("Time", CellKind.NUMERIC, 1.1f),
                TableColumn("Pace", CellKind.NUMERIC, 0.9f),
                TableColumn("Avg HR", CellKind.NUMERIC, 1f).takeIf { withHeartRate },
            )
        DataTable(
            columns,
            runs.map { run ->
                val c = runCells(run, units)
                listOf(c.date, c.name, c.distance, c.time, c.pace, c.heartRate).take(columns.size)
            },
        )
    }
}

@Composable
private fun PacesCard(plan: PlanContext?) {
    val paces = plan?.paces.orEmpty()
    if (paces.isEmpty()) return
    val units = LocalUnits.current
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader("Current paces", plan?.planName)
        PACE_ZONES.filter { it in paces }.forEach { zone ->
            val band = paces.getValue(zone)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                ZoneDot(ext.zone(zone))
                Text(zone.nameWithCode, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(units.paceRange(band.fastSecPerMi, band.slowSecPerMi), style = DataStyles.table)
            }
        }
    }
}

@Composable
private fun NextDays(state: DashboardState) {
    val today = state.today ?: return
    val plan = state.plan ?: return
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Next $UPCOMING_DAYS days",
            "${today.format(Dates.dayMonth)} – ${today.plusDays(UPCOMING_DAYS - 1L).format(Dates.dayMonth)}",
        )
        (0 until UPCOMING_DAYS).forEach { offset ->
            val date = today.plusDays(offset.toLong())
            val entries = plan.upcoming.filter { it.date == date }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.ml)) {
                Muted(date.format(Dates.weekdayDay), Modifier.width(56.dp))
                if (entries.isEmpty()) {
                    Text("Rest", style = MaterialTheme.typography.bodySmall, color = ext.faint)
                } else {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        entries.forEach { EntryChip(it, Modifier.fillMaxWidth(), singleLine = true) }
                    }
                }
            }
        }
    }
}
