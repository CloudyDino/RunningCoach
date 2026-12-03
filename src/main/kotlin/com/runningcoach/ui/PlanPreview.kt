package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlannedWeek
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.wholeMinutes
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext
import java.time.DayOfWeek
import kotlin.math.roundToLong

/** The preview card, built as the form is filled in (SPEC AC 114), then the preview's Checks card (SPEC AC 115). */
@Composable
internal fun PreviewCard(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val plan = state.preview
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Preview",
            plan?.let { "${it.spec.startDate.format(Dates.dayMonthYear)} – ${it.spec.raceDate.format(Dates.dayMonthYear)}" },
        )
        (state.validation as? PlanValidation.Blocked)?.let { Notice(it.message, tone = Tone.DANGER) }
        if (plan == null) {
            Muted(
                "The preview builds as you fill in the form; nothing is written to intervals.icu until you create the plan.",
                small = false,
            )
            return@Panel
        }
        // The plan is built either way; the notice says how far below the ceiling it peaks (SPEC AC 60).
        val units = LocalUnits.current
        state.warning?.let { warning -> Notice(warning.message { units.volume(plan.spec.method.volumeUnit, it) }, tone = Tone.ATTENTION) }
        PlanPreview(plan, state.selectedWeek, holder::selectWeek)
    }
    if (state.checks.isNotEmpty()) ChecksCard(state.checks)
}

/** The colour role of a preview week bar: a down week's is the hairline (SPEC AC 82), every other week's its phase's. */
enum class BarRole { PHASE, HAIRLINE }

fun barRole(week: PlannedWeek): BarRole = if (week.downWeek) BarRole.HAIRLINE else BarRole.PHASE

/**
 * The plan's figures, its weekly volume against the ceiling with [selectedWeek]'s bar outlined, and a peek at that
 * week's workouts; clicking a bar selects its week through [onSelectWeek]. Every week's workouts show on request.
 */
@Composable
internal fun PlanPreview(
    plan: GeneratedPlan,
    selectedWeek: Int,
    onSelectWeek: (Int) -> Unit,
) {
    val units = LocalUnits.current
    val distance = plan.spec.method.volumeUnit == VolumeUnit.DISTANCE_M

    fun shown(v: Double): Double = if (distance) units.of(v) else v / SECONDS_PER_MINUTE

    fun volume(v: Double): String = if (distance) units.distance(v) else "${wholeMinutes(v)}"
    val volumeUnit = if (distance) units.distanceLabel else "min"
    val weeks = (0 until plan.spec.weeks).map { plan.weekVolume(it) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.wide), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        MiniFigure("Weeks", "${plan.spec.weeks}")
        MiniFigure("Runs", "${plan.workouts.size}")
        MiniFigure("Peak week", volume(weeks.maxOrNull() ?: 0.0), volumeUnit)
        MiniFigure("VDOT", formatOneDecimal(plan.spec.anchorVdot))
    }
    val phases = phasesFor(plan)
    val downWeeks = plan.weeks.any { barRole(it) == BarRole.HAIRLINE }
    BarChart(
        weeks.mapIndexed { i, v ->
            val color =
                when (plan.weeks.getOrNull(i)?.let(::barRole)) {
                    BarRole.HAIRLINE -> ext.hairline
                    BarRole.PHASE, null -> phaseColor(phases[i])
                }
            ChartBar("${shown(v).roundToLong()}", shown(v), BarKind.PAST, color = color)
        },
        { "${it.roundToLong()}" },
        height = 180.dp,
        ceiling = shown(plan.spec.volumeCeiling),
        ceilingLabel = "ceiling ${volume(plan.spec.volumeCeiling)} $volumeUnit",
        selected = selectedWeek,
        onBarClick = onSelectWeek,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
        PlanPhase.entries.filter { it in phases }.forEach { LegendItem(phaseLabel(it), phaseColor(it)) }
        if (downWeeks) LegendItem("Down week", ext.hairline)
    }
    Hairline()
    WeekPeek(plan, selectedWeek, ::volume, volumeUnit)
    var allWeeks by remember { mutableStateOf(false) }
    AppButton(if (allWeeks) "Hide the other weeks" else "Show all weeks", { allWeeks = !allWeeks }, kind = ButtonKind.GHOST)
    if (allWeeks) AllWeeks(plan, ::volume, volumeUnit)
}

/** The width of the weekday column of the week peek. */
private val PeekDayWidth = 52.dp

/** How large a Checks row's pass or fail mark is. */
private val CheckMarkSize = 16.dp

/**
 * Week [week] of [plan], day by day from its start through its race: each workout's chip and, for one of several steps,
 * those steps as the calendar lists them, or Rest; a lead-in with no run says so instead.
 */
@Composable
private fun WeekPeek(
    plan: GeneratedPlan,
    week: Int,
    volume: (Double) -> String,
    volumeUnit: String,
) {
    val units = LocalUnits.current
    val spec = plan.spec
    val monday = spec.folderStart.plusWeeks(week.toLong())
    val workouts = plan.workouts.filter { it.weekIndex == week }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text(
                "Week ${week + 1} · ${monday.format(Dates.dayMonth)} – ${monday.with(DayOfWeek.SUNDAY).format(Dates.dayMonth)}",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
            )
            if (plan.weeks.getOrNull(week)?.downWeek == true) Tag("Down week")
            Muted("${volume(plan.weekVolume(week))} $volumeUnit")
        }
        val leadIn = emptyLeadInLabel(plan)?.takeIf { week == 0 }
        if (leadIn != null) {
            Muted(leadIn)
            return@Column
        }
        DayOfWeek.entries.map(monday::with).filter { it in spec.startDate..spec.raceDate }.forEach { date ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                Cap(date.format(Dates.weekdayDay), Modifier.width(PeekDayWidth).padding(top = Spacing.xs))
                val day = workouts.filter { it.date == date }
                if (day.isEmpty()) {
                    Muted("Rest", Modifier.padding(top = Spacing.xxs))
                    return@Row
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    day.forEach { w ->
                        WorkoutChip(w.name, meta = null, workoutColor(w), ChipLook.PLANNED, singleLine = true)
                        // A one-step workout's title already says what its step does.
                        stepRows(WorkoutDoc(w.steps), units).takeIf { it.size > 1 }?.let(::oneLine)?.let { Muted(it) }
                    }
                }
            }
        }
    }
}

/** Every week's workouts as planned chips, the empty lead-in's rest included. */
@Composable
private fun AllWeeks(
    plan: GeneratedPlan,
    volume: (Double) -> String,
    volumeUnit: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.ml)) {
        emptyLeadInLabel(plan)?.let { label ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Cap("Week 1 · ${plan.spec.startDate.format(Dates.dayMonth)}")
                Muted(label)
            }
        }
        plan.workouts.groupBy { it.weekIndex }.forEach { (week, workouts) ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    Cap("Week ${week + 1} · ${workouts.first().date.format(Dates.dayMonth)}")
                    Muted("${volume(plan.weekVolume(week))} $volumeUnit")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    workouts.forEach { w ->
                        WorkoutChip(
                            "${dayLabel(w.date.dayOfWeek)} · ${w.name}",
                            meta = null,
                            color = workoutColor(w),
                            look = ChipLook.PLANNED,
                            singleLine = true,
                        )
                    }
                }
            }
        }
    }
}

/** A planned workout's chip colour: the race's, else its main zone's. */
@Composable
private fun workoutColor(w: PlannedWorkout): Color =
    if (w.kind == WorkoutKind.RACE) ext.race else ext.zone(WorkoutClassifier.mainZone(w.steps))

/** The Checks card: each check passing or failing, with why when it fails, under a count of those that pass. */
@Composable
private fun ChecksCard(checks: List<CheckRow>) {
    val passed = checks.count { it.passed }
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Checks",
            badge = { Tag("$passed of ${checks.size} pass", if (passed == checks.size) Tone.SUCCESS else Tone.ATTENTION) },
        )
        checks.forEach { check ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Icon(
                    if (check.passed) AppIcons.Check else AppIcons.Close,
                    if (check.passed) "Passes" else "Fails",
                    Modifier.size(CheckMarkSize),
                    tint = if (check.passed) ext.success else MaterialTheme.colorScheme.error,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    Text(check.name, style = MaterialTheme.typography.bodySmall)
                    if (!check.passed) Muted(check.detail)
                }
            }
        }
    }
}

/**
 * The lead-in week's row text when the plan has a lead-in that keeps no run, so the preview says the days before the
 * first full week are rest instead of skipping the week; null otherwise.
 */
internal fun emptyLeadInLabel(plan: GeneratedPlan): String? {
    val spec = plan.spec
    if (spec.leadInWeeks == 0 || plan.workouts.any { it.weekIndex == 0 }) return null
    val firstMonday = spec.folderStart.plusWeeks(spec.weekIndex(1).toLong())
    return "Lead-in: rest, plan starts Monday ${firstMonday.format(Dates.dayMonth)}"
}

/** A plan phase's bar colour: base, build and peak borrow the E, T and I zone colours; taper is the violet data colour. */
@Composable
private fun phaseColor(phase: PlanPhase): Color =
    when (phase) {
        PlanPhase.BASE -> ext.zoneE
        PlanPhase.BUILD -> ext.zoneT
        PlanPhase.PEAK -> ext.zoneI
        PlanPhase.TAPER -> ext.data2
    }

private fun phaseLabel(phase: PlanPhase): String =
    when (phase) {
        PlanPhase.BASE -> "Base"
        PlanPhase.BUILD -> "Build"
        PlanPhase.PEAK -> "Peak"
        PlanPhase.TAPER -> "Taper"
    }
