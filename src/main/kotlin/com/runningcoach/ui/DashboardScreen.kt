package com.runningcoach.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.sp
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinSec
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Gap
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Sparkline
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.ext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToLong

private val DAY_MONTH = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val DAY_MONTH_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
private val WEEKDAY_DAY = DateTimeFormatter.ofPattern("EEE d", Locale.UK)
private val WEEKDAY_DAY_MONTH = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)
private const val BASELINE_DAYS = 21L
private const val SPARK_DAYS = 14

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
    val stack = LocalWindowWidth.current < Breakpoints.Rail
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
        WellnessTiles(state.wellness, stack)
        Split(stack, 7f, 5f, { RecentRuns(state.recent) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Gap)) {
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

/** Two columns weighted [a]:[b], or stacked when [stack]. */
@Composable
fun Split(
    stack: Boolean,
    a: Float,
    b: Float,
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) {
    if (stack) {
        Column(verticalArrangement = Arrangement.spacedBy(Gap)) {
            first()
            second()
        }
    } else {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            Box(Modifier.weight(a).fillMaxHeight()) { first() }
            Box(Modifier.weight(b).fillMaxHeight()) { second() }
        }
    }
}

@Composable
private fun Headline(state: DashboardState) {
    val units = LocalUnits.current
    val today = state.today
    val thisWeek = state.weeks.lastOrNull()
    val previous = state.weeks.dropLast(1)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val monday = thisWeek?.weekStart
        Cap(if (monday != null) "This week · ${monday.format(DAY_MONTH)} – ${monday.plusDays(6).format(DAY_MONTH_YEAR)}" else "This week")
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                thisWeek?.let { units.distance(it.distanceM) } ?: "–",
                style = MaterialTheme.typography.displayLarge,
                color = ext.figure,
            )
            Text(
                " ${units.distanceLabel}",
                style = MaterialTheme.typography.headlineSmall.copy(fontSize = 26.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        Text(weekSentence(state, today), style = MaterialTheme.typography.headlineSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            previous.lastOrNull()?.let { MiniFigure("Last week", units.distance(it.distanceM), units.distanceLabel) }
            if (previous.isNotEmpty()) {
                MiniFigure("${previous.size}-wk avg", units.distance(previous.sumOf { it.distanceM } / previous.size), units.distanceLabel)
            }
            MiniFigure("Runs", "${state.weeks.sumOf { it.runCount }}", "in ${state.weeks.size} wk")
        }
    }
}

@Composable
private fun weekSentence(
    state: DashboardState,
    today: LocalDate?,
): String {
    val units = LocalUnits.current
    val plan = state.plan
    val runs = state.weeks.lastOrNull()?.runCount ?: 0
    if (plan == null || plan.plannedThisWeek == 0) {
        return if (runs == 0) "No runs yet this week." else "$runs ${if (runs == 1) "run" else "runs"} so far this week."
    }
    val toGo =
        plan.thisWeek
            .filter { it.state == EntryState.PLANNED && (today == null || it.date >= today) }
            .sumOf { it.plannedDistanceM ?: 0.0 }
    val togoText = if (toGo > 0) ", ${units.distanceWithUnit(toGo)} to go." else "."
    val missed = plan.thisWeek.count { it.state == EntryState.MISSED }
    val missedText = if (missed > 0) " $missed missed." else ""
    return "${plan.doneThisWeek} of ${plan.plannedThisWeek} planned runs done$togoText$missedText"
}

@Composable
private fun VolumeCard(state: DashboardState) {
    val units = LocalUnits.current
    val plan = state.plan
    val past = state.weeks
    val bars =
        past.mapIndexed { i, w ->
            val now = i == past.lastIndex
            ChartBar(
                label = whole(units.of(w.distanceM)),
                value = units.of(w.distanceM),
                kind = if (now) BarKind.NOW else BarKind.PAST,
                target = if (now) plan?.plannedDistanceThisWeekM?.takeIf { it > 0 }?.let(units::of) else null,
            )
        } +
            plan?.plannedWeeks.orEmpty().filter { it.second > 0 }.map { (_, m) ->
                ChartBar(whole(units.of(m)), units.of(m), BarKind.PLANNED)
            }
    val first = past.firstOrNull()?.weekStart
    val last = (plan?.plannedWeeks?.lastOrNull { it.second > 0 }?.first ?: past.lastOrNull()?.weekStart)?.plusDays(6)
    val ahead = plan?.plannedWeeks?.count { it.second > 0 } ?: 0
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        PanelHeader(
            "Running distance by week",
            if (first != null && last != null) {
                "${first.format(DAY_MONTH)} – ${last.format(DAY_MONTH_YEAR)}" + if (ahead > 0) " · $ahead weeks planned" else ""
            } else {
                null
            },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            LegendItem("Completed", ext.barPast)
            LegendItem("This week", ext.barNow)
            if (ahead > 0) LegendItem("Planned", MaterialTheme.colorScheme.onSurfaceVariant, dashed = true)
        }
        if (bars.isEmpty()) {
            Muted("No runs in the last 12 weeks.")
        } else {
            BarChart(bars, ::whole)
        }
    }
}

@Composable
private fun TodayCard(state: DashboardState) {
    val units = LocalUnits.current
    val today = state.today
    val plan = state.plan
    val todays = plan?.upcoming?.filter { it.date == today }.orEmpty()
    val next = plan?.upcoming?.firstOrNull { today != null && it.date > today }
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        Cap(if (today != null) "Today · ${today.format(WEEKDAY_DAY_MONTH)}" else "Today")
        when {
            todays.isNotEmpty() ->
                todays.forEach { entry ->
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(entry.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp))
                        Column(horizontalAlignment = Alignment.End) {
                            entry.plannedDistanceM?.let { Text(units.distanceWithUnit(it), style = DataStyle.copy(fontSize = 18.sp)) }
                            if (entry.state == EntryState.COMPLETED) Tag("Done", Tone.SUCCESS)
                        }
                    }
                    entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
                        Text(
                            text.trim(),
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            style = DataStyle.copy(fontSize = 12.5.sp, lineHeight = 20.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            state.planUnavailable ->
                Muted("The plan's details could not be read from intervals.icu. Refresh to try again.", small = false)
            plan == null -> if (state.loading) Muted("Reading the plan…", small = false)
            plan.planId == null -> Muted("No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.", small = false)
            else -> Text("Rest day", style = MaterialTheme.typography.titleLarge)
        }
        next?.let { Muted("Next: ${it.date.format(WEEKDAY_DAY)} · ${it.title}") }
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
                            .padding(vertical = 4.dp),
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

/** Wellness fields the dashboard shows, in order, with their label, unit, colour slot and whether lower is better. */
private data class WellnessField(
    val key: String,
    val title: String,
    val lowerIsBetter: Boolean,
    val format: (Double) -> String,
)

private val WELLNESS_FIELDS =
    listOf(
        WellnessField("hrv", "HRV", false) { "${it.roundToLong()} ms" },
        WellnessField("restingHR", "Resting heart rate", true) { "${it.roundToLong()} bpm" },
        WellnessField("sleepSecs", "Sleep", false) { formatSleep(it) },
    )

private fun formatSleep(sec: Double): String {
    val minutes = (sec / 60).roundToLong()
    return "${minutes / 60}h ${(minutes % 60).toString().padStart(2, '0')}m"
}

@Composable
private fun WellnessTiles(
    series: List<WellnessSeries>,
    stack: Boolean,
) {
    val tiles =
        WELLNESS_FIELDS.mapNotNull { f ->
            series.firstOrNull { it.field == f.key }?.takeIf { it.points.isNotEmpty() }?.let { f to it }
        }
    if (tiles.isEmpty()) return
    val colors = listOf(ext.data1, ext.data2, ext.data3)
    val content: @Composable (Int, Modifier) -> Unit = { i, m -> WellnessTile(tiles[i].first, tiles[i].second, colors[i % colors.size], m) }
    if (stack && LocalWindowWidth.current < Breakpoints.CompactChips) {
        Column(verticalArrangement = Arrangement.spacedBy(Gap)) { tiles.indices.forEach { content(it, Modifier.fillMaxWidth()) } }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Gap)) { tiles.indices.forEach { content(it, Modifier.weight(1f)) } }
    }
}

@Composable
private fun WellnessTile(
    field: WellnessField,
    series: WellnessSeries,
    color: Color,
    modifier: Modifier,
) {
    val (lastDate, last) = series.points.last()
    val baselinePoints = series.points.filter { (d, _) -> d < lastDate && ChronoUnit.DAYS.between(d, lastDate) <= BASELINE_DAYS }
    val baseline = baselinePoints.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
    val spark = series.points.takeLast(SPARK_DAYS)
    Panel(modifier) {
        PanelHeader(field.title, "Last $SPARK_DAYS days")
        Text(field.format(last), style = MaterialTheme.typography.headlineMedium)
        if (baseline != null) {
            val delta = last - baseline
            val good = if (field.lowerIsBetter) delta <= 0 else delta >= 0
            val sign = if (delta >= 0) "+" else "−"
            val deltaText =
                if (field.key ==
                    "sleepSecs"
                ) {
                    "$sign${(kotlin.math.abs(delta) / 60).roundToLong()}m"
                } else {
                    "$sign${field.format(kotlin.math.abs(delta))}"
                }
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = if (good) ext.success else ext.attention)) { append(deltaText) }
                    append(" vs ${field.format(baseline)} baseline")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Sparkline(spark.map { it.second }, color)
        Row {
            Muted(spark.first().first.format(DAY_MONTH), Modifier.weight(1f))
            Muted(lastDate.format(DAY_MONTH))
        }
    }
}

@Composable
private fun RecentRuns(recent: List<RunActivity>) {
    val units = LocalUnits.current
    val runs = recent.take(10)
    Panel(Modifier.fillMaxWidth().fillMaxHeight()) {
        PanelHeader(
            "Recent runs",
            runs
                .takeIf {
                    it.isNotEmpty()
                }?.let {
                    "Last ${it.size} · ${it.last().startDateLocal.format(
                        DAY_MONTH,
                    )} – ${it.first().startDateLocal.format(DAY_MONTH_YEAR)}"
                },
        )
        if (runs.isEmpty()) {
            Muted("No runs in the last 12 weeks.")
            return@Panel
        }
        val narrow = LocalWindowWidth.current < Breakpoints.CalendarStrips
        TableRow(header = true, cells = listOfNotNull("Date", "Run", "Distance", "Time", "Pace", if (narrow) null else "Avg HR"))
        runs.forEach { a ->
            val pace =
                if (a.distanceM != null && a.distanceM > 0 && a.movingTimeSec != null) {
                    units.pace(a.movingTimeSec / (a.distanceM / METERS_PER_MILE)).substringBefore(' ')
                } else {
                    "–"
                }
            TableRow(
                header = false,
                cells =
                    listOfNotNull(
                        a.startDateLocal.format(DAY_MONTH),
                        a.name ?: a.type ?: "Run",
                        a.distanceM?.let(units::distanceWithUnit) ?: "–",
                        a.movingTimeSec?.let { formatMinSec(it.toLong()) } ?: "–",
                        pace,
                        if (narrow) null else a.averageHeartrate?.let { "${it.roundToLong()} bpm" } ?: "–",
                    ),
            )
        }
    }
}

@Composable
private fun TableRow(
    header: Boolean,
    cells: List<String>,
) {
    val weights = listOf(0.9f, 2.4f, 1.1f, 1.1f, 0.9f, 1f)
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = if (header) 0.dp else 7.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            cells.forEachIndexed { i, text ->
                val numeric = i >= 2
                Box(Modifier.weight(weights[i]), contentAlignment = if (numeric) Alignment.CenterEnd else Alignment.CenterStart) {
                    if (header) {
                        Cap(text)
                    } else {
                        Text(
                            text,
                            style = if (numeric) DataStyle.copy(fontSize = 13.sp) else MaterialTheme.typography.bodyMedium,
                            color = if (i == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Hairline(Modifier.padding(top = if (header) 8.dp else 0.dp))
    }
}

private val ZONE_LABELS =
    listOf(
        Zone.E to "Easy (E)",
        Zone.M to "Marathon (M)",
        Zone.SUB_T to "Sub-threshold",
        Zone.T to "Threshold (T)",
        Zone.I to "Interval (I)",
        Zone.R to "Repetition (R)",
    )

@Composable
private fun PacesCard(plan: PlanContext?) {
    val paces = plan?.paces.orEmpty()
    if (paces.isEmpty()) return
    val units = LocalUnits.current
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader("Current paces", plan?.planName)
        ZONE_LABELS.filter { it.first in paces }.forEach { (zone, label) ->
            val band = paces.getValue(zone)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ZoneDot(ext.zone(zone))
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                val fast = units.pace(band.fastSecPerMi)
                val text =
                    if (fast ==
                        units.pace(band.slowSecPerMi)
                    ) {
                        fast
                    } else {
                        "${fast.substringBefore(' ')}–${units.pace(band.slowSecPerMi)}"
                    }
                Text(text, style = DataStyle.copy(fontSize = 13.sp))
            }
        }
    }
}

@Composable
private fun NextDays(state: DashboardState) {
    val today = state.today ?: return
    val plan = state.plan ?: return
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader("Next $UPCOMING_DAYS days", "${today.format(DAY_MONTH)} – ${today.plusDays(UPCOMING_DAYS - 1L).format(DAY_MONTH)}")
        (0 until UPCOMING_DAYS).forEach { offset ->
            val date = today.plusDays(offset.toLong())
            val entries = plan.upcoming.filter { it.date == date }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Muted(date.format(WEEKDAY_DAY), Modifier.width(56.dp))
                if (entries.isEmpty()) {
                    Text("Rest", style = MaterialTheme.typography.bodySmall, color = ext.faint)
                } else {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        entries.forEach { WorkoutChip(it, singleLine = true) }
                    }
                }
            }
        }
    }
}

private fun whole(v: Double): String = "${v.roundToLong()}"

/** A plain-language title for a suggestion card: the workout's new title, the value change, or the rule's reason. */
fun suggestionTitle(s: Suggestion): String {
    val before = s.before?.name
    val after = s.after?.name
    return when {
        before != null && after != null && before != after -> "Change \"$before\" to \"$after\""
        s.currentValue != null && s.proposedValue != null -> "${s.currentValue} → ${s.proposedValue}"
        after != null -> "Edit \"$after\""
        else -> s.reason.substringBefore(". ").removeSuffix(".")
    }
}
