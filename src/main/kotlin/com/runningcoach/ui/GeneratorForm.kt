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
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.AnchorCandidate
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
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.FormSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.toJavaLocalDate
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToLong

internal val RACE_DISTANCE_LABELS =
    mapOf(
        METERS_PER_MILE to "Mile",
        FIVE_K_M to "5K",
        TEN_K_M to "10K",
        FIFTEEN_K_M to "15K",
        HALF_MARATHON_M to "Half marathon",
        MARATHON_M to "Marathon",
    )

private val METHOD_DETAILS =
    mapOf(
        MethodId.DANIELS to "Phased build, E/M/T/I/R paces, distance-based",
        MethodId.SINGLES to "Sub-threshold most days, time-based",
    )

/** The plan form: plan type, method, the type's fields, days, ceiling, notes, fitness anchor and hard efforts. */
@Composable
internal fun FormCard(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val errors = state.shownErrors
    val units = LocalUnits.current
    Panel(Modifier.fillMaxWidth(), spacing = Spacing.xl) {
        PlanTypeSelector(state, holder)
        Labelled("Method") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                MethodId.entries.forEach { method ->
                    OptionCard(method.displayName, state.method == method, { holder.setMethod(method) }, detail = METHOD_DETAILS[method])
                }
            }
        }
        PlanTypeFields(state, holder)
        PlanNoticeRows(state, holder)
        Labelled("Runs per week and available days", error = errors[PlanRequestValidator.FIELD_RUNS_PER_WEEK]) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.l),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Stepper(state.runsPerWeek, 1, DayOfWeek.entries.size, holder::setRunsPerWeek)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    DayOfWeek.entries.forEach { day ->
                        DayToggle(day, day !in state.unavailableDays, state.limitedLabel(day)) { holder.toggleUnavailableDay(day) }
                    }
                }
            }
        }
        LongRunRow(state, holder) {
            Labelled("Long run day", error = errors[PlanRequestValidator.FIELD_LONG_RUN_DAY]) {
                Dropdown(DayOfWeek.entries, state.longRunDay, ::dayName, holder::setLongRunDay, fillWidth = true)
            }
        }
        VolumeFields(state, holder)
        Hairline()
        Text("Fitness anchor", style = MaterialTheme.typography.titleSmall)
        val estimate = state.selectedAnchor?.takeIf { state.anchorEstimated }
        when {
            state.candidates.isNotEmpty() -> Unit
            estimate != null -> Notice(estimatedAnchorText(estimate, state.typicalEasyPace, units))
            else -> Muted(PlanRequestValidator.NO_ANCHOR_MESSAGE)
        }
        state.candidates.forEach { c ->
            OptionCard(
                "${distanceLabel(c.distanceM, units)} · ${formatDuration(c.timeSec.roundToLong())}",
                c == state.selectedAnchor,
                { holder.selectAnchor(c) },
                detail = "${c.source.label} · ${c.date.toJavaLocalDate().format(Dates.dayMonthYear)}",
                trailing = "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(c))}",
            )
            // A ticked run as slow as the athlete's easy running would set every pace too slow (QA-1).
            val run = state.recentRuns.firstOrNull { it.id == c.activityId }
            if (AnchorSelector.looksEasy(c, state.typicalEasyPace, run)) Notice(AnchorSelector.LOOKS_EASY_WARNING, tone = Tone.ATTENTION)
        }
        ManualRaceForm(holder)
        Hairline()
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Text("Hard efforts", style = MaterialTheme.typography.titleSmall)
            Muted("Tick runs that were races or workouts")
        }
        HardEfforts(state, holder::toggleHardEffort)
    }
}

/**
 * The fitness anchor section's line while paces are [estimate]d from the easy runs (QA-1): the typical [easyPace] it
 * reads and the VDOT it gives, and how to set them from a real effort instead.
 */
internal fun estimatedAnchorText(
    estimate: AnchorCandidate,
    easyPace: Double?,
    units: Units,
): String {
    val from = easyPace?.let { " (typical ${units.pace(it)})" }.orEmpty()
    return "No race or hard effort yet, so paces are estimated from your easy runs$from: VDOT " +
        "${formatOneDecimal(AnchorSelector.anchorVdot(estimate))}. Enter a race result or tick a hard effort to set them " +
        "from a real effort."
}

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
        StepperButton("−", "Fewer runs per week", value > min) { onChange(value - 1) }
        Text("$value", Modifier.width(28.dp), style = DataStyles.control, textAlign = TextAlign.Center)
        StepperButton("+", "More runs per week", value < max) { onChange(value + 1) }
    }
}

@Composable
private fun StepperButton(
    text: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(FormSize.stepperButton, FormSize.control)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = if (enabled) MaterialTheme.colorScheme.onSurface else ext.faint)
    }
}

/**
 * A weekday's available toggle; a limited one, with its [limitedLabel] as the tooltip, is marked by a quieter fill (SPEC
 * AC 60).
 */
@Composable
private fun DayToggle(
    day: DayOfWeek,
    available: Boolean,
    limitedLabel: String?,
    onClick: () -> Unit,
) {
    if (limitedLabel != null) {
        WithTooltip(limitedLabel) { DayToggleBox(day, available, limited = true, onClick) }
    } else {
        DayToggleBox(day, available, limited = false, onClick)
    }
}

@Composable
private fun DayToggleBox(
    day: DayOfWeek,
    available: Boolean,
    limited: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val fill =
        when {
            !available -> colors.background
            limited -> colors.surfaceVariant
            else -> colors.primaryContainer
        }
    Box(
        Modifier
            .size(44.dp, 34.dp)
            .clip(MaterialTheme.shapes.small)
            .background(fill)
            .border(1.dp, if (available) colors.primary else colors.outline, MaterialTheme.shapes.small)
            .toggleable(available, role = Role.Checkbox, onValueChange = { onClick() })
            .semantics { contentDescription = "${dayName(day)} available" },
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
    val ceilingLabel = ceilingLabel(state.planType)
    FieldRow(
        {
            Field(
                "Current weekly volume",
                state.currentVolumeText(perUnit),
                { holder.setCurrentVolumeIn(it, perUnit) },
                placeholder = state.currentVolumeHint(perUnit),
                suffix = suffix,
                error = state.shownErrors[GeneratorHolder.FIELD_CURRENT_VOLUME],
                onBlur = { holder.leave(GeneratorHolder.FIELD_CURRENT_VOLUME) },
            )
        },
        {
            // A Post-race plan builds from V_race and has no ceiling (SPEC AC 108).
            if (ceilingLabel != null) {
                Field(
                    ceilingLabel,
                    state.ceilingText(perUnit),
                    { holder.setCeilingIn(it, perUnit) },
                    placeholder = state.ceilingHint(perUnit),
                    suffix = suffix,
                    error = state.shownErrors[PlanRequestValidator.FIELD_VOLUME_CEILING],
                    onBlur = { holder.leave(PlanRequestValidator.FIELD_VOLUME_CEILING) },
                )
            }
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
 * The lookback's likely races and workouts with a tick box each, the rest behind "Show all" (SPEC AC 113); ticked
 * runs count as hard efforts for the anchor.
 */
@Composable
internal fun HardEfforts(
    state: GeneratorState,
    onToggleHardEffort: (String) -> Unit,
) {
    val units = LocalUnits.current
    val rows = state.hardEffortRows
    // With no real effort to anchor on, an estimate from the easy runs included (QA-1), every run is offered to tick.
    val noEffort = state.selectedAnchor == null || state.anchorEstimated
    var expanded by remember(rows.shown.isEmpty(), noEffort) {
        mutableStateOf(rows.shown.isEmpty() && noEffort)
    }
    val runs = if (expanded) state.recentRuns else rows.shown
    if (state.recentRuns.isEmpty()) {
        Muted("No recent runs.")
        return
    }
    if (rows.shown.isEmpty() && !expanded) {
        Muted("No races or workouts found — Show all ${state.recentRuns.size} runs to pick one")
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
                onCheckedChange = { onToggleHardEffort(runs[i].id) },
                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
            )
        },
        onRowClick = { onToggleHardEffort(runs[it].id) },
    )
    // Collapsing hides runs only when some are not likely races or workouts.
    if (rows.hidden > 0) {
        AppButton(
            if (expanded) "Show likely races and workouts" else "Show all ${state.recentRuns.size} runs",
            { expanded = !expanded },
            kind = ButtonKind.GHOST,
        )
    }
}

/** A standard race distance by name, `Half marathon`; "Race" for any other, which the race picker never offers. */
internal fun raceDistanceName(distanceM: Double): String = RACE_DISTANCE_LABELS[distanceM] ?: "Race"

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
