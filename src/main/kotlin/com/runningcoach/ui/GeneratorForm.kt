package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.FIFTEEN_K_M
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.label
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.parseRaceTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToLong

private val RACE_DISTANCE_LABELS =
    mapOf(
        METERS_PER_MILE to "Mile",
        FIVE_K_M to "5K",
        TEN_K_M to "10K",
        FIFTEEN_K_M to "15K",
        HALF_MARATHON_M to "Half marathon",
        MARATHON_M to "Marathon",
    )

/** What a plan builds toward; only a race plan exists so far, the others show as coming. */
private enum class PlanGoal(
    val label: String,
) {
    RACE("Race"),
    BASE("Base · soon"),
    MAINTENANCE("Maintenance · soon"),
    POST_RACE("Post-race · soon"),
}

private val METHOD_DETAILS =
    mapOf(
        MethodId.DANIELS to "Phased build, E/M/T/I/R paces, distance-based",
        MethodId.SINGLES to "Sub-threshold most days, time-based",
    )

/** The plan form: goal, method, race, dates, days, ceiling, fitness anchor and hard efforts. */
@Composable
internal fun FormCard(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val errors = state.fieldErrors
    val units = LocalUnits.current
    Panel(Modifier.fillMaxWidth(), spacing = Spacing.xl) {
        Labelled("Goal") {
            Segmented(PlanGoal.entries, PlanGoal.RACE, PlanGoal::label, {}, enabled = { it == PlanGoal.RACE })
        }
        Labelled("Method") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                MethodId.entries.forEach { method ->
                    OptionCard(method.displayName, state.method == method, { holder.setMethod(method) }, detail = METHOD_DETAILS[method])
                }
            }
        }
        // Rows and tab order: Plan name, Race distance, then Start date, Race date (SPEC AC 127).
        FieldRow(
            { Field("Plan name", state.name, holder::setName, error = errors[GeneratorHolder.FIELD_NAME]) },
            {
                Labelled("Race distance", error = errors[PlanRequestValidator.FIELD_RACE_DISTANCE]) {
                    Dropdown(
                        AnchorSelector.STANDARD_DISTANCES_M,
                        state.raceDistanceM,
                        { distanceLabel(it, units) },
                        holder::setRaceDistance,
                        fillWidth = true,
                    )
                }
            },
        )
        FieldRow(
            {
                DateField(
                    "Start date",
                    state.startDate,
                    holder::setStartDate,
                    holder::startSelectable,
                    error = errors[PlanRequestValidator.FIELD_START_DATE],
                    help = state.weeksHelp(),
                )
            },
            {
                DateField(
                    "Race date",
                    state.raceDate,
                    holder::setRaceDate,
                    holder::raceSelectable,
                    error = errors[PlanRequestValidator.FIELD_RACE_DATE],
                )
            },
        )
        val patternHelp = GeneratorHolder.RUN_PATTERN_HELP.takeIf { state.runPatternInferred }
        Labelled("Runs per week and available days", error = errors[PlanRequestValidator.FIELD_RUNS_PER_WEEK], help = patternHelp) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.l),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Stepper(state.runsPerWeek, 1, DayOfWeek.entries.size, holder::setRunsPerWeek)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    DayOfWeek.entries.forEach { day -> DayToggle(day, day !in state.unavailableDays) { holder.toggleUnavailableDay(day) } }
                }
            }
        }
        FieldRow(
            {
                Labelled("Long run day", error = errors[PlanRequestValidator.FIELD_LONG_RUN_DAY], help = patternHelp) {
                    Dropdown(DayOfWeek.entries, state.longRunDay, ::dayName, holder::setLongRunDay, fillWidth = true)
                }
            },
            {
                Field(
                    "Goal time",
                    state.goalTime,
                    holder::setGoalTime,
                    placeholder = RACE_TIME_PLACEHOLDER,
                    help = "Optional; a layoff moves it, never the paces",
                    error = errors[GeneratorHolder.FIELD_GOAL_TIME],
                )
            },
        )
        VolumeFields(state, holder)
        Hairline()
        Text("Fitness anchor", style = MaterialTheme.typography.titleSmall)
        if (state.candidates.isEmpty()) Muted(PlanRequestValidator.NO_ANCHOR_MESSAGE)
        state.candidates.forEach { c ->
            OptionCard(
                "${distanceLabel(c.distanceM, units)} · ${formatDuration(c.timeSec.roundToLong())}",
                c == state.selectedAnchor,
                { holder.selectAnchor(c) },
                detail = "${c.source.label} · ${c.date.format(Dates.dayMonthYear)}",
                trailing = "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(c))}",
            )
        }
        ManualRaceForm(holder)
        Hairline()
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text("Hard efforts", style = MaterialTheme.typography.titleSmall)
            Muted("Tick runs that were races or workouts")
        }
        HardEfforts(state, holder)
    }
}

/** Two fields side by side, or stacked below the Compact width so nothing overflows. */
@Composable
private fun FieldRow(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) = Split(
    LocalWindowWidth.current < Breakpoints.Compact,
    1f,
    1f,
    first,
    second,
    gap = Spacing.l,
    stackedGap = Spacing.xl,
    equalHeight = false,
)

@Composable
private fun Stepper(
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .height(38.dp)
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, colors.outline, MaterialTheme.shapes.small)
            .background(colors.background),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StepperButton("−", value > min) { onChange(value - 1) }
        Text("$value", Modifier.width(28.dp), style = DataStyles.control, textAlign = TextAlign.Center)
        StepperButton("+", value < max) { onChange(value + 1) }
    }
}

@Composable
private fun StepperButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(Modifier.size(34.dp, 38.dp).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = if (enabled) MaterialTheme.colorScheme.onSurface else ext.faint)
    }
}

@Composable
private fun DayToggle(
    day: DayOfWeek,
    available: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(44.dp, 34.dp)
            .clip(MaterialTheme.shapes.small)
            .background(if (available) colors.primaryContainer else colors.background)
            .border(1.dp, if (available) colors.primary else colors.outline, MaterialTheme.shapes.small)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            dayLabel(day),
            style =
                MaterialTheme.typography.bodySmall.copy(
                    fontWeight = if (available) FontWeight.Medium else FontWeight.Normal,
                    textDecoration = if (available) null else TextDecoration.LineThrough,
                ),
            color = if (available) colors.onSurface else colors.onSurfaceVariant,
        )
    }
}

/**
 * The current weekly volume the plan starts from and the weekly ceiling beside it, in the display unit (distance
 * plans) or minutes (time plans); the holder converts and keeps the typed text. A calendar that could not be read is
 * noted under them.
 */
@Composable
private fun VolumeFields(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val units = LocalUnits.current
    val unit = methodFor(state.method).volumeUnit
    val distance = unit == VolumeUnit.DISTANCE_M
    val perUnit = if (distance) units.metres else SECONDS_PER_MINUTE.toDouble()
    val suffix = if (distance) units.distanceLabel else "min"
    FieldRow(
        {
            Field(
                "Current weekly volume",
                state.currentVolumeText(perUnit),
                { holder.setCurrentVolumeIn(it, perUnit) },
                placeholder = state.currentVolumeHint(perUnit),
                suffix = suffix,
                help = "Blank for your mean of the last ${Analytics.CURRENT_VOLUME_WEEKS} completed weeks",
                error = state.fieldErrors[GeneratorHolder.FIELD_CURRENT_VOLUME],
            )
        },
        {
            Field(
                "Weekly ceiling",
                state.ceilingText(perUnit),
                { holder.setCeilingIn(it, perUnit) },
                placeholder = state.ceilingHint(perUnit),
                suffix = suffix,
                help = state.ceilingHelp { units.volume(unit, it) },
                error = state.fieldErrors[PlanRequestValidator.FIELD_VOLUME_CEILING],
            )
        },
    )
    state.calendarNote?.let { Muted(it) }
}

/** A hand-entered race result: date, standard distance and finish time (`h:mm:ss` or `m:ss`). */
@Composable
private fun ManualRaceForm(holder: GeneratorHolder) {
    var open by remember { mutableStateOf(false) }
    val date = remember { mutableStateOf<LocalDate?>(null) }
    var distanceM by remember { mutableStateOf(FIVE_K_M) }
    var time by remember { mutableStateOf("") }
    val units = LocalUnits.current
    if (!open) {
        AppButton("Add a race result", { open = true }, kind = ButtonKind.GHOST, icon = AppIcons.Plus)
        return
    }
    val parsedTime = parseRaceTime(time)?.toDouble()
    Panel(Modifier.fillMaxWidth(), spacing = Spacing.ml) {
        FieldRow({
            DateField("Date", date.value, { date.value = it }, holder::manualRaceSelectable)
        }, { Field("Finish time", time, { time = it }, placeholder = RACE_TIME_PLACEHOLDER) })
        Labelled("Distance") {
            Dropdown(AnchorSelector.STANDARD_DISTANCES_M, distanceM, { distanceLabel(it, units) }, { distanceM = it }, fillWidth = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Add",
                {
                    if (parsedTime != null) {
                        withCurrentDate(date) { holder.addManualRace(it, distanceM, parsedTime) }
                    }
                    date.value = null
                    time = ""
                    open = false
                },
                kind = ButtonKind.PRIMARY,
                enabled = date.value != null && parsedTime != null,
            )
            AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST)
        }
    }
}

/**
 * The lookback's recent and hard-looking runs with a tick box each, the rest behind "Show all" (SPEC AC 113); ticked
 * runs count as hard efforts for the anchor.
 */
@Composable
private fun HardEfforts(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val units = LocalUnits.current
    var expanded by remember { mutableStateOf(false) }
    val rows = state.hardEffortRows
    val runs = if (expanded) state.recentRuns else rows.shown
    if (state.recentRuns.isEmpty()) {
        Muted("No recent runs.")
        return
    }
    DataTable(
        listOf(
            TableColumn("Date", CellKind.CAPTION, width = 52.dp),
            TableColumn("Run", CellKind.TEXT, weight = 1f),
            TableColumn("", CellKind.TAG),
            TableColumn("Distance", CellKind.NUMERIC),
            TableColumn("Time", CellKind.NUMERIC, width = 64.dp),
        ),
        runs.map { run ->
            val c = runCells(run, units)
            listOf(c.date, c.name, if (run.race) "Race" else "", c.distance, c.time)
        },
        header = false,
        hairlines = false,
        leading = { i ->
            Checkbox(
                checked = runs[i].id in state.hardEffortIds,
                onCheckedChange = { holder.toggleHardEffort(runs[i].id) },
                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
            )
        },
        onRowClick = { holder.toggleHardEffort(runs[it].id) },
    )
    // Collapsing hides runs only when some are neither recent nor hard-looking.
    if (rows.hidden > 0) {
        AppButton(
            if (expanded) "Show recent and hard-looking runs" else "Show all ${state.recentRuns.size} runs",
            { expanded = !expanded },
            kind = ButtonKind.GHOST,
        )
    }
}

/** A standard race distance by name, any other distance in [units]. */
internal fun distanceLabel(
    distanceM: Double,
    units: Units,
): String = RACE_DISTANCE_LABELS[distanceM] ?: units.distanceWithUnit(distanceM)

internal fun dayLabel(day: DayOfWeek): String =
    day.name
        .take(3)
        .lowercase()
        .replaceFirstChar { it.uppercase() }

private fun dayName(day: DayOfWeek): String = day.name.lowercase().replaceFirstChar { it.uppercase() }

/** The placeholder of every race and goal time field (`parseRaceTime`). */
internal const val RACE_TIME_PLACEHOLDER = "h:mm:ss"
