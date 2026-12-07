package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.LegendMark
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TriageSize
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.format

/** Above this many weeks, the chart labels every other week. */
private const val LABEL_EVERY_WEEK_UP_TO = 10

/** Chips a changed week's row shows on each side before counting the rest. */
private const val ROW_CHIPS = 3

/** The Realign card's verdict line ([realignVerdict]): each label, then its figures in the data type. */
@Composable
internal fun RealignVerdict(chart: RealignChart) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.section), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        realignVerdict(chart, LocalUnits.current).forEach { (label, figures) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                Text(figures, style = DataStyles.table, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The weekly volume chart of [chart] (SPEC AC 144): each week's current volume as a dashed outline, the realigned one
 * filled in its phase's colour inside it, an away week hatched, the ceiling as a dashed line; then its legend.
 */
@Composable
internal fun RealignWeekChart(chart: RealignChart) {
    val units = LocalUnits.current
    val colors = ext
    val value = { v: Double -> if (chart.unit == VolumeUnit.DISTANCE_M) units.of(v) else v / SECONDS_PER_MINUTE }
    val every = if (chart.weeks.size > LABEL_EVERY_WEEK_UP_TO) 2 else 1
    val bars =
        chart.weeks.mapIndexed { i, week ->
            ChartBar(
                label = week.monday.format(Dates.dayMonth).takeIf { i % every == 0 },
                value = value(week.proposedVolume),
                kind = BarKind.PAST,
                color = phaseColor(week.phase, colors),
                outline = value(week.nowVolume),
                hatched = week.away,
            )
        }
    val unitLabel = volumeLabel(chart.unit, units)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        BarChart(
            bars,
            { formatDecimal(it) },
            ceiling = chart.ceiling?.let(value),
            ceilingLabel = chart.ceiling?.let { "ceiling ${volumeFigure(chart.unit, it, units)} $unitLabel" },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.l), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            LegendItem("Now", MaterialTheme.colorScheme.onSurfaceVariant, LegendMark.DASHED_BOX)
            PlanPhaseName.entries.forEach { LegendItem(phaseLabel(it), phaseColor(it, colors)) }
            if (chart.weeks.any { it.away }) LegendItem("Away", colors.spanHoliday, LegendMark.HATCHED)
        }
    }
}

/** "Biggest changes": the weeks of [chart] whose volume moves most ([biggestChanges]), each a [WeekChangeRow]. */
@Composable
internal fun BiggestChanges(chart: RealignChart) {
    val changes = biggestChanges(chart.weeks)
    if (changes.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Cap("Biggest changes")
        changes.forEach { WeekChangeRow(it, chart.unit) }
    }
}

/** A changed week: "Week of 14 Dec", its volume now and realigned, then the workouts it drops struck through and the ones it adds. */
@Composable
private fun WeekChangeRow(
    change: WeekChange,
    unit: VolumeUnit,
) {
    val units = LocalUnits.current
    val stacked = LocalWindowWidth.current < Breakpoints.Medium
    val label = "Week of ${change.week.monday.format(Dates.dayMonth)}"
    val figures = volumeChange(unit, change.week.nowVolume, change.week.proposedVolume, units)
    val chips =
        @Composable { m: Modifier ->
            WorkoutChange(change.removed.map { it.spec() }, change.added.map { it.spec() }, m, limit = ROW_CHIPS)
        }
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Muted(figures)
            }
            chips(Modifier)
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            Text(
                label,
                Modifier.width(TriageSize.weekLabel),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                figures,
                Modifier.width(TriageSize.weekFigure),
                style = DataStyles.small,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            chips(Modifier.weight(1f))
        }
    }
}

/** The realigned plan's workouts in [chart] with their text, day by day, as "Show workout text" reveals them. */
@Composable
internal fun RealignWorkoutText(chart: RealignChart) {
    Inset {
        chart.weeks.flatMap { it.proposed }.forEach { workout ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text(
                    workout.date.format(Dates.weekdayDayMonth),
                    Modifier.width(TriageSize.dayLabel),
                    style = DataStyles.small,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Column(Modifier.weight(1f)) {
                    Text(workout.chip.title, style = MaterialTheme.typography.bodyMedium)
                    if (workout.text.isNotBlank()) {
                        Text(
                            workout.text,
                            style = DataStyles.text,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
