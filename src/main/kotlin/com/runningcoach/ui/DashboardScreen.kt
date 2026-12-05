package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WellnessReadiness
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.LegendMark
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
import com.runningcoach.ui.components.WorkoutProfile
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.StripSize
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.figure
import com.runningcoach.ui.theme.headlineUnit
import com.runningcoach.ui.theme.tileUnit
import kotlinx.coroutines.delay
import java.time.Instant

/** How often the "Updated … ago" stamp is read again. */
private const val STAMP_TICK_MS = 60_000L

/**
 * The season strip, one headline figure and sentence, the weekly chart, today's workout, readiness and the suggestions
 * summary, then recent runs, paces and the week ahead.
 */
@Composable
fun DashboardScreen(
    holder: DashboardHolder,
    suggestions: SuggestionsHolder,
    connect: ConnectHolder,
    onNavigate: (AppTab) -> Unit,
) {
    val state by holder.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    // The suggestions preview's analysis runs again as soon as it is shown after its inputs changed on another tab.
    LaunchedEffect(suggestionsState.stale) { suggestions.analyseIfStale() }
    val names by connect.state.collectAsState()
    val session = names.session
    val selected = session?.selectedAthleteId?.collectAsState()?.value
    val width = LocalWindowWidth.current
    // Below the Expanded width the two-column card rows stack; below the Medium width the season strip compresses.
    val stack = width < Breakpoints.Expanded
    val plan = state.plan
    val planText = plan?.planName?.let { name -> listOfNotNull(name, plan.planWeek).joinToString(", ") }
    val tiles = wellnessSummaries(state.wellness)
    var trends by remember { mutableStateOf(false) }
    Page(
        "Dashboard",
        context = selected?.let(names::nameOf),
        contextDetail = planText,
        loading = state.loading,
        actions = {
            // The stamp shows from the Medium width.
            if (width >= Breakpoints.Medium) state.loadedAt?.let { UpdatedStamp(it, holder::now) }
            IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading)
        },
    ) {
        state.error?.let { ErrorText(it) }
        plan?.season?.let { SeasonCard(it, compact = width < Breakpoints.Medium) }
        Split(stack, 4f, 7f, { Headline(state) }, { VolumeCard(state) })
        val readiness = state.readiness
        val cards =
            listOfNotNull<@Composable (Modifier) -> Unit>(
                { m -> TodayCard(state, m) },
                readiness?.let { view ->
                    { m -> ReadinessCard(view, m, trends, if (tiles.isEmpty()) null else ({ trends = !trends })) }
                },
                { m -> SuggestionsSummaryCard(suggestionsState, { onNavigate(AppTab.SUGGESTIONS) }, m) },
            )
        when {
            // Today, Readiness and Suggestions side by side when wide; Suggestions under the other two at medium widths.
            width >= Breakpoints.Wide -> Panes(false, TODAY_ROW_WEIGHTS.take(cards.size), equalHeight = true) { i, m -> cards[i](m) }
            width >= Breakpoints.Medium -> {
                Panes(false, listOf(1f, 1f).take(cards.size - 1), equalHeight = true) { i, m -> cards[i](m) }
                cards.last()(Modifier)
            }
            else -> cards.forEach { it(Modifier) }
        }
        if (trends) WellnessTiles(tiles)
        Split(stack, 7f, 5f, { RecentRuns(state.recent) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PacesCard(state.plan)
                NextDays(state)
            }
        })
        Hairline()
        Muted(
            "Distances, times, heart rate, HRV, resting heart rate and sleep are intervals.icu's own figures. Weekly totals " +
                "count runs of type Run, Trail Run and Virtual Run; a run paired with a workout of the applied plan is split " +
                "into easy and threshold-and-faster running by that workout's planned steps. Paces come from the applied " +
                "plan's labelled steps, and the VDOT and any band it does not label from those paces. Readiness compares " +
                "the last ${WellnessReadiness.RECENT_DAYS} days' mean with the ${WellnessReadiness.BASELINE_DAYS} days " +
                "before them, mean ± 1 SD; the trend tiles' baselines are $BASELINE_DAYS-day means.",
        )
    }
}

/** The widths of Today, Readiness and Suggestions side by side. */
private val TODAY_ROW_WEIGHTS = listOf(5f, 4f, 3f)

/** "Updated … ago" for [loadedAt], read again each minute from [now]. */
@Composable
private fun UpdatedStamp(
    loadedAt: Instant,
    now: () -> Instant,
) {
    var text by remember { mutableStateOf(updatedText(loadedAt, now())) }
    LaunchedEffect(loadedAt) {
        while (true) {
            text = updatedText(loadedAt, now())
            delay(STAMP_TICK_MS)
        }
    }
    Muted(text)
}

@Composable
private fun Headline(state: DashboardState) {
    val units = LocalUnits.current
    val thisWeek = state.weeks.lastOrNull()
    val previous = state.weeks.dropLast(1)
    Column(
        Modifier.fillMaxSize().padding(vertical = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.l, Alignment.CenterVertically),
    ) {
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
            val easy = state.easyShare
            if (easy != null) {
                MiniFigure("$EASY_SHARE_WEEKS-wk easy share", percent(easy), "%")
            } else {
                MiniFigure("Runs", "${state.weeks.sumOf { it.runCount }}", "in ${state.weeks.size} wk")
            }
        }
    }
}

@Composable
private fun VolumeCard(state: DashboardState) {
    val units = LocalUnits.current
    val chart = state.volumeChart(units)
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
            if (chart.split) {
                LegendItem("Easy", ext.zoneE)
                LegendItem("Threshold and faster", ext.zoneT)
                if (chart.notInPlan) LegendItem("Not in the plan", ext.zoneRest)
            } else {
                LegendItem("Completed", ext.barPast)
                LegendItem("This week", ext.barNow)
            }
            if (chart.weeksAhead > 0) LegendItem("Planned", MaterialTheme.colorScheme.onSurfaceVariant, LegendMark.DASHED_BOX)
            if (chart.ceiling != null) LegendItem("Ceiling", MaterialTheme.colorScheme.onSurfaceVariant, LegendMark.DASHED_LINE)
        }
        if (chart.bars.isEmpty()) {
            Muted("No runs in the last 12 weeks.")
        } else {
            BarChart(
                chart.bars,
                ::wholeNumber,
                ceiling = chart.ceiling,
                ceilingLabel = chart.ceiling?.let { "ceiling ${wholeNumber(it)} ${units.distanceLabel}" },
                stackColors = VolumeStack.entries.map { stackColor(it) },
            )
        }
    }
}

/** A weekly bar's stacked part's colour: easy in the E zone's, harder running in T's, runs not in the plan in the neutral rest grey. */
@Composable
private fun stackColor(part: VolumeStack): Color =
    when (part) {
        VolumeStack.NOT_IN_PLAN -> ext.zoneRest
        VolumeStack.EASY -> ext.zoneE
        VolumeStack.HARD -> ext.zoneT
    }

/** Today's workouts, each with its title, volume and main set's pace, its shape and its steps on one line, then the next one. */
@Composable
private fun TodayCard(
    state: DashboardState,
    modifier: Modifier = Modifier,
) {
    val units = LocalUnits.current
    val today = state.today
    val next = state.plan?.upcoming?.firstOrNull { today != null && it.date > today }
    Panel(modifier.fillMaxWidth().fillMaxHeight()) {
        Cap(if (today != null) "Today · ${today.format(Dates.weekdayDayMonth)}" else "Today")
        when (state.todayView) {
            TodayView.WORKOUTS ->
                state.todaysWorkouts.forEach { entry ->
                    val doc = entry.workout?.doc
                    val rows = stepRows(doc, units)
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                        Text(entry.title, Modifier.weight(1f), style = MaterialTheme.typography.figure)
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            val volume =
                                entry.plannedDistanceM?.let(units::distanceWithUnit)
                                    ?: entry.plannedTimeSec?.let { units.volume(VolumeUnit.TIME_SEC, it) }
                            volume?.let { Text(it, style = DataStyles.figure) }
                            mainSet(rows, doc, units)?.let { step ->
                                val zone = step.zone ?: Zone.E
                                Text(
                                    "${zone.shortCode ?: zone.displayName} pace ${step.pace}",
                                    style = DataStyles.table,
                                    color = ext.zone(zone),
                                )
                            }
                            if (entry.state == EntryState.COMPLETED) Tag("Done", Tone.SUCCESS)
                        }
                    }
                    val bars = profileBars(doc)
                    if (bars.isNotEmpty()) WorkoutProfile(bars, height = StripSize.profileToday)
                    oneLine(rows)?.let { Muted(it, maxLines = 2) }
                }
            TodayView.UNAVAILABLE ->
                Muted("The plan's details could not be read from intervals.icu. Refresh to try again.", small = false)
            TodayView.LOADING -> Muted("Reading the plan…", small = false)
            TodayView.NOTHING -> Unit
            TodayView.NO_PLAN -> Muted("No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.", small = false)
            TodayView.REST -> Text("Rest day", style = MaterialTheme.typography.titleLarge)
        }
        if (today != null) next?.let { Muted(upNext(today, it)) }
    }
}

/** The wellness tiles in equal columns, as many to a row as fit at [TileMinWidth] or wider (SPEC AC 108). */
@Composable
private fun WellnessTiles(tiles: List<WellnessSummary>) {
    if (tiles.isEmpty()) return
    val colors = listOf(ext.data1, ext.data2, ext.data3)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val perRow = tilesPerRow(maxWidth).coerceAtMost(tiles.size)
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
            tiles.indices.chunked(perRow).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                    row.forEach { i -> WellnessTile(tiles[i], colors[i % colors.size], Modifier.weight(1f).fillMaxHeight()) }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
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
        Text(
            buildAnnotatedString {
                append(tile.field.value(tile.last))
                tile.field.unit?.let { unit ->
                    withStyle(
                        MaterialTheme.typography.tileUnit
                            .toSpanStyle()
                            .copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                    ) {
                        append(" $unit")
                    }
                }
            },
            style = MaterialTheme.typography.headlineMedium,
        )
        val change = tile.changeText
        if (tile.baseline != null && change != null) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = if (tile.improving == true) ext.successText else ext.attentionText)) { append(change) }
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
        val columns = recentRunColumns(LocalWindowWidth.current)
        DataTable(
            columns.map { TableColumn(it.title, it.kind, it.weight) },
            runs.map { run -> runCells(run, units).let { cells -> columns.map { it.cell(cells) } } },
        )
    }
}

/**
 * The VDOT the plan's paces imply and its pace bands, or "No anchor" when they imply no VDOT (SPEC AC 106); paces the
 * plan estimated from the easy runs are marked so (QA-1).
 */
@Composable
private fun PacesCard(plan: PlanContext?) {
    val paces = plan?.paces.orEmpty()
    if (paces.isEmpty()) return
    val units = LocalUnits.current
    val card = paceCard(paces)
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader("Current paces") {
            Text(
                card.vdot?.let { "VDOT ${formatOneDecimal(it)}${if (plan?.pacesEstimated == true) " · estimated" else ""}" }
                    ?: "No anchor",
                style = DataStyles.table,
            )
        }
        // Paces with no race or hard effort behind them say so (QA-1).
        if (plan?.pacesEstimated == true) Muted(ESTIMATED_PACES_TEXT)
        card.rows.forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                ZoneDot(ext.zone(row.zone))
                Text(row.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(units.paceRange(row.band.fastSecPerMi, row.band.slowSecPerMi), style = DataStyles.table)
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
