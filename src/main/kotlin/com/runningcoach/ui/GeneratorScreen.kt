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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.app.CreateResult
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.FIFTEEN_K_M
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatMinSec
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.methodFor
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Gap
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.theme.DataStyle
import com.runningcoach.ui.theme.ext
import java.time.DayOfWeek
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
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

private val SHORT_DATE = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val LONG_DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
private const val SECONDS_PER_MINUTE = 60
private const val GOAL_RACE = "Race"

/** The plan generator: form and anchors on the left, the read-only preview on the right, write actions pinned below. */
@Composable
fun GeneratorScreen(
    holder: GeneratorHolder,
    connect: ConnectHolder,
) {
    val state by holder.state.collectAsState()
    val names by connect.state.collectAsState()
    val athlete =
        names.session
            ?.selectedAthleteId
            ?.collectAsState()
            ?.value
    val stack = LocalWindowWidth.current < Breakpoints.Rail
    Page(
        "New plan",
        context = athlete?.let { "for ${names.nameOf(it)}" },
        loading = state.loading,
        actions = { IconAction(AppIcons.Refresh, "Reload athlete data", { holder.load() }, enabled = !state.loading) },
        footer = { WriteBar(state, holder, athlete?.let(names::nameOf)) },
    ) {
        state.error?.let { ErrorText(it) }
        Split(stack, 5f, 6f, { FormCard(state, holder) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Gap)) {
                PreviewCard(state, holder)
                state.result?.let { CreateResultView(it) }
            }
        })
    }
    state.replacePrompt?.let { info ->
        AlertDialog(
            onDismissRequest = holder::declineReplace,
            shape = MaterialTheme.shapes.large,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Replace the applied plan?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "\"${info.currentPlanName}\" is applied, with ${info.futureWorkoutEventCount} of its workouts on the calendar " +
                        "from today. Applying the new plan replaces it.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = { AppButton("Replace", { holder.confirmReplace() }, kind = ButtonKind.DANGER) },
            dismissButton = { AppButton("Cancel", holder::declineReplace, kind = ButtonKind.GHOST) },
        )
    }
}

@Composable
private fun FormCard(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val errors = state.fieldErrors
    Panel(Modifier.fillMaxWidth(), spacing = 14.dp) {
        Labelled("Goal") {
            Segmented(
                listOf(GOAL_RACE, "Base", "Maintenance", "Post-race"),
                GOAL_RACE,
                { if (it == GOAL_RACE) it else "$it · soon" },
                {},
                enabled = { it == GOAL_RACE },
            )
        }
        Labelled("Method") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionCard("Daniels", state.method == MethodId.DANIELS, {
                    holder.setMethod(MethodId.DANIELS)
                }, detail = "Phased build, E/M/T/I/R paces, distance-based")
                OptionCard("Norwegian Singles", state.method == MethodId.SINGLES, {
                    holder.setMethod(MethodId.SINGLES)
                }, detail = "Sub-threshold most days, time-based")
            }
        }
        FieldRow(
            {
                Labelled("Race distance", errors[PlanRequestValidator.FIELD_RACE_DISTANCE]) {
                    Dropdown(
                        AnchorSelector.STANDARD_DISTANCES_M,
                        state.raceDistanceM,
                        ::distanceLabel,
                        holder::setRaceDistance,
                        Modifier.fillMaxWidth(),
                        fillWidth = true,
                    )
                }
            },
            {
                Field(
                    "Race date",
                    state.raceDate,
                    holder::setRaceDate,
                    placeholder = "YYYY-MM-DD",
                    error = errors[PlanRequestValidator.FIELD_RACE_DATE],
                )
            },
        )
        val start = parseIsoDateOrNull(state.startDate)
        val race = parseIsoDateOrNull(state.raceDate)
        val weeksHelp =
            if (start != null &&
                race != null &&
                race > start
            ) {
                "${ChronoUnit.WEEKS.between(start, race) + 1} weeks to race day"
            } else {
                "A Monday"
            }
        FieldRow(
            {
                Field(
                    "Start date",
                    state.startDate,
                    holder::setStartDate,
                    placeholder = "YYYY-MM-DD",
                    help = weeksHelp,
                    error = errors[PlanRequestValidator.FIELD_START_DATE],
                )
            },
            { Field("Plan name", state.name, holder::setName, error = errors[GeneratorHolder.FIELD_NAME]) },
        )
        Labelled("Runs per week and available days", errors[PlanRequestValidator.FIELD_RUNS_PER_WEEK]) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Stepper(state.runsPerWeek, 1, DayOfWeek.entries.size, holder::setRunsPerWeek)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayOfWeek.entries.forEach { day -> DayToggle(day, day !in state.unavailableDays) { holder.toggleUnavailableDay(day) } }
                }
            }
        }
        FieldRow(
            {
                Labelled("Long run day", errors[PlanRequestValidator.FIELD_LONG_RUN_DAY]) {
                    Dropdown(
                        DayOfWeek.entries,
                        state.longRunDay,
                        ::dayName,
                        holder::setLongRunDay,
                        Modifier.fillMaxWidth(),
                        fillWidth = true,
                    )
                }
            },
            { CeilingField(state, holder) },
        )
        Hairline()
        Text("Fitness anchor", style = MaterialTheme.typography.titleSmall)
        if (state.candidates.isEmpty()) Muted(PlanRequestValidator.NO_ANCHOR_MESSAGE)
        state.candidates.forEach { c ->
            OptionCard(
                "${distanceLabel(c.distanceM)} · ${formatMinSec(c.timeSec.roundToLong())}",
                c == state.selectedAnchor,
                { holder.selectAnchor(c) },
                detail = "${sourceLabel(c.source)} · ${c.date.format(LONG_DATE)}",
            )
        }
        ManualRaceForm(holder)
        Hairline()
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Hard efforts", style = MaterialTheme.typography.titleSmall)
            Muted("Tick runs that were races or workouts")
        }
        HardEfforts(state, holder)
    }
}

@Composable
private fun Labelled(
    label: String,
    error: String? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
        error?.let { ErrorText(it) }
    }
}

/** Two fields side by side, or stacked in a narrow window so nothing overflows. */
@Composable
private fun FieldRow(
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) {
    if (LocalWindowWidth.current < Breakpoints.CompactChips) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            first()
            second()
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) { first() }
            Box(Modifier.weight(1f)) { second() }
        }
    }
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
            .height(
                38.dp,
            ).clip(MaterialTheme.shapes.small)
            .border(1.dp, colors.outline, MaterialTheme.shapes.small)
            .background(colors.background),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StepperButton("−", value > min) { onChange(value - 1) }
        Text(
            "$value",
            Modifier.width(28.dp),
            style = DataStyle.copy(fontSize = 14.sp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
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
 * The weekly ceiling in the display unit (distance plans) or minutes (time plans); the holder keeps metres or seconds.
 * The typed text is kept as typed and only replaced when the holder's value changes from elsewhere.
 */
@Composable
private fun CeilingField(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val units = LocalUnits.current
    val distance = methodFor(state.method).volumeUnit == VolumeUnit.DISTANCE_M
    val factor = if (distance) (if (units == Units.MILES) METERS_PER_MILE else 1000.0) else SECONDS_PER_MINUTE.toDouble()

    fun shown(raw: String) = raw.toDoubleOrNull()?.let { formatOneDecimal(it / factor).removeSuffix(".0") } ?: raw
    var text by remember { mutableStateOf(shown(state.ceilingInput)) }
    LaunchedEffect(state.ceilingInput, factor) {
        val mine = text.toDoubleOrNull()?.let { formatDecimal(it * factor) }
        if (mine != state.ceilingInput) text = shown(state.ceilingInput)
    }
    Field(
        "Weekly ceiling",
        text,
        { input ->
            text = input
            holder.setCeiling(input.toDoubleOrNull()?.let { formatDecimal(it * factor) } ?: input)
        },
        suffix = if (distance) units.distanceLabel else "min",
        help = "Default: your biggest week of the last 26",
        error = state.fieldErrors[PlanRequestValidator.FIELD_VOLUME_CEILING],
    )
}

/** A hand-entered race result: date, standard distance and finish time (`h:mm:ss` or `mm:ss`). */
@Composable
private fun ManualRaceForm(holder: GeneratorHolder) {
    var open by remember { mutableStateOf(false) }
    var date by remember { mutableStateOf("") }
    var distanceM by remember { mutableStateOf(FIVE_K_M) }
    var time by remember { mutableStateOf("") }
    if (!open) {
        AppButton("Add a race result", { open = true }, kind = ButtonKind.GHOST, icon = AppIcons.Plus)
        return
    }
    val parsedDate = parseIsoDateOrNull(date)
    val parsedTime = parseFinishTime(time)
    Panel(Modifier.fillMaxWidth(), spacing = 10.dp) {
        FieldRow({
            Field("Date", date, { date = it }, placeholder = "YYYY-MM-DD")
        }, { Field("Finish time", time, { time = it }, placeholder = "h:mm:ss") })
        Labelled("Distance") {
            Dropdown(
                AnchorSelector.STANDARD_DISTANCES_M,
                distanceM,
                ::distanceLabel,
                { distanceM = it },
                Modifier.fillMaxWidth(),
                fillWidth = true,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppButton(
                "Add",
                {
                    if (parsedDate != null && parsedTime != null) holder.addManualRace(parsedDate, distanceM, parsedTime)
                    date = ""
                    time = ""
                    open = false
                },
                kind = ButtonKind.PRIMARY,
                enabled = parsedDate != null && parsedTime != null,
            )
            AppButton("Cancel", { open = false }, kind = ButtonKind.GHOST)
        }
    }
}

@Composable
private fun HardEfforts(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val units = LocalUnits.current
    if (state.recentRuns.isEmpty()) {
        Muted("No recent runs.")
        return
    }
    Column {
        state.recentRuns.forEach { run ->
            Row(
                Modifier.fillMaxWidth().clickable { holder.toggleHardEffort(run.id) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = run.id in state.hardEffortIds,
                    onCheckedChange = { holder.toggleHardEffort(run.id) },
                    colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
                )
                Muted(run.startDateLocal.format(SHORT_DATE), Modifier.width(52.dp))
                Text(run.name ?: run.type ?: "Run", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                if (run.race) Tag("Race", Tone.PRIMARY)
                Text(run.distanceM?.let(units::distanceWithUnit) ?: "–", style = DataStyle.copy(fontSize = 13.sp))
                Text(
                    run.movingTimeSec?.let {
                        formatMinSec(it.toLong())
                    } ?: "–",
                    style = DataStyle.copy(fontSize = 13.sp),
                    modifier = Modifier.width(64.dp),
                )
            }
        }
    }
}

@Composable
private fun PreviewCard(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val plan = state.preview
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader("Preview", plan?.let { "${it.spec.startDate.format(LONG_DATE)} – ${it.spec.raceDate.format(LONG_DATE)}" }) {
            AppButton(
                if (plan ==
                    null
                ) {
                    "Preview plan"
                } else {
                    "Preview again"
                },
                { holder.preview() },
                kind =
                    if (plan ==
                        null
                    ) {
                        ButtonKind.PRIMARY
                    } else {
                        ButtonKind.SECONDARY
                    },
            )
        }
        (state.validation as? PlanValidation.Blocked)?.let { Notice(it.message, tone = Tone.DANGER) }
        if (plan == null) {
            Muted("Fill in the form and preview: nothing is written to intervals.icu until you create the plan.", small = false)
            return@Panel
        }
        PlanPreview(plan)
    }
}

@Composable
private fun PlanPreview(plan: GeneratedPlan) {
    val units = LocalUnits.current
    val distance = plan.spec.method.volumeUnit == VolumeUnit.DISTANCE_M

    fun volume(v: Double) = if (distance) units.distance(v) else "${(v / SECONDS_PER_MINUTE).roundToLong()}"
    val volumeUnit = if (distance) units.distanceLabel else "min"
    val weeks = (0 until plan.spec.weeks).map { plan.weekVolume(it) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MiniFigure("Weeks", "${plan.spec.weeks}")
        MiniFigure("Runs", "${plan.workouts.size}")
        MiniFigure("Peak week", volume(weeks.maxOrNull() ?: 0.0), volumeUnit)
        MiniFigure("VDOT", formatOneDecimal(plan.spec.anchorVdot))
    }

    fun shown(v: Double) = if (distance) units.of(v) else v / SECONDS_PER_MINUTE
    BarChart(
        weeks.mapIndexed { i, v ->
            val down = i > 0 && v < weeks[i - 1] * 0.85 && i < weeks.lastIndex
            ChartBar("${shown(v).roundToLong()}", shown(v), if (down) BarKind.DOWN else BarKind.PAST)
        },
        { "${it.roundToLong()}" },
        height = 180.dp,
        ceiling = shown(plan.spec.volumeCeiling),
        ceilingLabel = "ceiling ${volume(plan.spec.volumeCeiling)} $volumeUnit",
    )
    Hairline()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        plan.workouts.groupBy { it.weekIndex }.forEach { (week, workouts) ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Cap("Week ${week + 1} · ${workouts.first().date.format(SHORT_DATE)}")
                    Muted("${volume(plan.weekVolume(week))} $volumeUnit")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    workouts.forEach { w ->
                        val zoneColor =
                            if (w.kind == WorkoutKind.RACE) {
                                ext.race
                            } else {
                                ext.zone(MonthGrid.mainZone(PlanWorkout(0, 0, w.day, w.name, w.description, WorkoutDoc(w.steps))))
                            }
                        Row(
                            Modifier
                                .clip(MaterialTheme.shapes.extraSmall)
                                .border(1.dp, zoneColor.copy(alpha = 0.6f), MaterialTheme.shapes.extraSmall)
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ZoneDot(zoneColor, 7.dp)
                            Text("${dayLabel(w.date.dayOfWeek)} · ${w.name}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WriteBar(
    state: GeneratorState,
    holder: GeneratorHolder,
    athleteName: String?,
) {
    val canWrite = state.preview != null && !state.writing
    Column {
        Hairline()
        FlowRow(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = pagePadding(), vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Muted(
                "Writes a plan folder to intervals.icu. \"Create and apply\" also puts it on ${athleteName ?: "the athlete"}'s calendar.",
                Modifier.weight(1f),
            )
            AppButton("Create only", { holder.createOnly() }, enabled = canWrite)
            AppButton("Create and apply", { holder.createAndApply() }, kind = ButtonKind.PRIMARY, enabled = canWrite, busy = state.writing)
        }
    }
}

@Composable
private fun CreateResultView(result: CreateResult) {
    when (result) {
        is CreateResult.Success -> {
            Panel(Modifier.fillMaxWidth()) {
                val applied = if (result.applied) " and applied it" else ""
                Notice(
                    "Created the plan folder with ${result.workoutIds.size} workouts$applied.",
                    tone = Tone.SUCCESS,
                    icon = AppIcons.Check,
                )
                VerificationReportView(result.report)
            }
        }
        is CreateResult.FolderExists ->
            Notice(
                "A folder named \"${result.name}\" already exists; choose another plan name.",
                tone = Tone.DANGER,
            )
        is CreateResult.Failure -> Notice(result.message, tone = Tone.DANGER)
        CreateResult.Busy -> Notice("Another write for this athlete is still running.", tone = Tone.ATTENTION)
        // The holder turns this into the replace dialog and never stores it as a result.
        is CreateResult.NeedsReplaceConfirmation -> Unit
    }
}

/** Each check of [report] with its status and detail; failing checks are highlighted. */
@Composable
fun VerificationReportView(report: VerificationReport) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Checks", style = MaterialTheme.typography.titleSmall)
            if (report.passed) {
                Tag("${report.checks.size} of ${report.checks.size} pass", Tone.SUCCESS)
            } else {
                Tag("${report.failing.size} failing", Tone.DANGER)
            }
        }
        report.checks.forEach { check ->
            val (mark, tone) =
                when (check.status) {
                    CheckStatus.FAIL -> "✕" to MaterialTheme.colorScheme.error
                    else -> "✓" to ext.success
                }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(mark, style = MaterialTheme.typography.bodySmall, color = tone)
                Column(Modifier.weight(1f)) {
                    Text(check.name, style = MaterialTheme.typography.bodyMedium)
                    if (check.detail.isNotBlank()) Muted(check.detail)
                }
            }
        }
    }
}

private fun sourceLabel(source: AnchorSource): String =
    when (source) {
        AnchorSource.RACE -> "Race"
        AnchorSource.HARD_EFFORT -> "Hard effort"
        AnchorSource.MANUAL -> "Entered by hand"
    }

internal fun distanceLabel(distanceM: Double): String = RACE_DISTANCE_LABELS[distanceM] ?: "${formatDecimal(distanceM)} m"

private fun dayLabel(day: DayOfWeek): String =
    day.name
        .take(3)
        .lowercase()
        .replaceFirstChar { it.uppercase() }

private fun dayName(day: DayOfWeek): String = day.name.lowercase().replaceFirstChar { it.uppercase() }

/** Seconds in `h:mm:ss` or `mm:ss`, or null when [text] is neither or is not positive. */
private fun parseFinishTime(text: String): Double? {
    val parts = text.trim().split(":").map { it.toIntOrNull() ?: return null }
    if (parts.size !in 2..3 || parts.any { it < 0 } || parts.drop(1).any { it >= SECONDS_PER_MINUTE }) return null
    val seconds = parts.fold(0L) { total, part -> total * SECONDS_PER_MINUTE + part }
    return seconds.takeIf { it > 0 }?.toDouble()
}
