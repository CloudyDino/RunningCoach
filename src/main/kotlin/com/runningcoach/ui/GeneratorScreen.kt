package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.app.CreateResult
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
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
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatMinSec
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.methodFor
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlin.math.roundToLong

private val GENERATOR_PADDING = 16.dp
private val GENERATOR_SPACING = 8.dp

private val RACE_DISTANCE_LABELS =
    mapOf(
        METERS_PER_MILE to "Mile",
        FIVE_K_M to "5K",
        TEN_K_M to "10K",
        FIFTEEN_K_M to "15K",
        HALF_MARATHON_M to "Half marathon",
        MARATHON_M to "Marathon",
    )

private const val SECONDS_PER_MINUTE = 60

/** The plan generator: inputs, anchors, ceiling, read-only preview, and the two write actions with their results. */
@Composable
fun GeneratorScreen(holder: GeneratorHolder) {
    val state by holder.state.collectAsState()
    LazyColumn(Modifier.fillMaxSize().padding(GENERATOR_PADDING), verticalArrangement = Arrangement.spacedBy(GENERATOR_SPACING)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { holder.load() }, enabled = !state.loading) { Text("Reload athlete data") }
                if (state.loading) CircularProgressIndicator()
            }
            state.error?.let { GeneratorError(it) }
        }
        item { PlanInputs(state, holder) }
        item { GeneratorTitle("Fitness anchor") }
        if (state.candidates.isEmpty()) item { Text(PlanRequestValidator.NO_ANCHOR_MESSAGE) }
        items(state.candidates) { candidate ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = candidate == state.selectedAnchor, onClick = { holder.selectAnchor(candidate) })
                Text(anchorText(candidate))
            }
        }
        item { ManualRaceForm(holder) }
        item { GeneratorTitle("Recent runs — tick the hard efforts") }
        items(state.recentRuns) { run ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = run.id in state.hardEffortIds, onCheckedChange = { holder.toggleHardEffort(run.id) })
                val distance = run.distanceM?.let { "${formatOneDecimal(it / METERS_PER_MILE)} mi" } ?: "no distance"
                val time = run.movingTimeSec?.let { formatMinSec(it.toLong()) } ?: "no time"
                Text("${run.startDateLocal.toLocalDate()}  $distance  $time${if (run.race) "  (race)" else ""}")
            }
        }
        item {
            Button(onClick = { holder.preview() }) { Text("Preview") }
            (state.validation as? PlanValidation.Blocked)?.let { GeneratorError(it.message) }
        }
        state.preview?.let { plan -> previewItems(plan) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(GENERATOR_SPACING), verticalAlignment = Alignment.CenterVertically) {
                val canWrite = state.preview != null && !state.writing
                Button(onClick = { holder.createOnly() }, enabled = canWrite) { Text("Create only") }
                Button(onClick = { holder.createAndApply() }, enabled = canWrite) { Text("Create and apply") }
                if (state.writing) CircularProgressIndicator()
            }
            state.result?.let { CreateResultView(it) }
        }
    }
    state.replacePrompt?.let { info ->
        AlertDialog(
            onDismissRequest = holder::declineReplace,
            title = { Text("Replace the applied plan?") },
            text = {
                Text(
                    "\"${info.currentPlanName}\" is applied, with ${info.futureWorkoutEventCount} of its workouts on the calendar " +
                        "from today. Applying the new plan replaces it.",
                )
            },
            confirmButton = { TextButton(onClick = { holder.confirmReplace() }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = holder::declineReplace) { Text("Cancel") } },
        )
    }
}

/** Each check of [report] with its status and detail; failing checks are highlighted. */
@Composable
fun VerificationReportView(report: VerificationReport) {
    Column {
        GeneratorTitle(if (report.passed) "Verification passed" else "Verification failed: ${report.failing.size} checks")
        report.checks.forEach { check ->
            val line = "${check.status}  ${check.name}: ${check.detail}"
            if (check.status == CheckStatus.FAIL) GeneratorError(line) else Text(line)
        }
    }
}

@Composable
private fun PlanInputs(
    state: GeneratorState,
    holder: GeneratorHolder,
) {
    val errors = state.fieldErrors
    Column(verticalArrangement = Arrangement.spacedBy(GENERATOR_SPACING)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MethodId.entries.forEach { method ->
                RadioButton(selected = state.method == method, onClick = { holder.setMethod(method) })
                Text(method.name.lowercase().replaceFirstChar { it.uppercase() })
            }
        }
        LabelledField("Plan name", state.name, holder::setName, errors[GeneratorHolder.FIELD_NAME])
        LabelledField("Race date (YYYY-MM-DD)", state.raceDate, holder::setRaceDate, errors[PlanRequestValidator.FIELD_RACE_DATE])
        Picker("Race distance", AnchorSelector.STANDARD_DISTANCES_M, state.raceDistanceM, ::distanceLabel, holder::setRaceDistance)
        errors[PlanRequestValidator.FIELD_RACE_DISTANCE]?.let { GeneratorError(it) }
        LabelledField("Start date (a Monday)", state.startDate, holder::setStartDate, errors[PlanRequestValidator.FIELD_START_DATE])
        Picker("Runs per week", (1..DayOfWeek.entries.size).toList(), state.runsPerWeek, Int::toString, holder::setRunsPerWeek)
        errors[PlanRequestValidator.FIELD_RUNS_PER_WEEK]?.let { GeneratorError(it) }
        Text("Unavailable days")
        FlowRow {
            DayOfWeek.entries.forEach { day ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = day in state.unavailableDays, onCheckedChange = { holder.toggleUnavailableDay(day) })
                    Text(dayLabel(day))
                }
            }
        }
        Picker("Long run day", DayOfWeek.entries, state.longRunDay, ::dayLabel, holder::setLongRunDay)
        errors[PlanRequestValidator.FIELD_LONG_RUN_DAY]?.let { GeneratorError(it) }
        val unit = if (methodFor(state.method).volumeUnit == VolumeUnit.DISTANCE_M) "metres" else "seconds"
        OutlinedTextField(
            value = state.ceilingInput,
            onValueChange = { holder.setCeiling(it) },
            label = { Text("Weekly volume ceiling ($unit)") },
            isError = PlanRequestValidator.FIELD_VOLUME_CEILING in errors,
            singleLine = true,
        )
        errors[PlanRequestValidator.FIELD_VOLUME_CEILING]?.let { GeneratorError(it) }
    }
}

/** A hand-entered race result: date, standard distance and finish time (`h:mm:ss` or `mm:ss`). */
@Composable
private fun ManualRaceForm(holder: GeneratorHolder) {
    var date by remember { mutableStateOf("") }
    var distanceM by remember { mutableStateOf(FIVE_K_M) }
    var time by remember { mutableStateOf("") }
    val parsedDate =
        try {
            LocalDate.parse(date.trim())
        } catch (e: DateTimeParseException) {
            null
        }
    val parsedTime = parseFinishTime(time)
    Column {
        GeneratorTitle("Add a race result")
        Row(horizontalArrangement = Arrangement.spacedBy(GENERATOR_SPACING), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(date, { date = it }, label = { Text("Date (YYYY-MM-DD)") }, singleLine = true)
            Picker("Distance", AnchorSelector.STANDARD_DISTANCES_M, distanceM, ::distanceLabel) { distanceM = it }
            OutlinedTextField(time, { time = it }, label = { Text("Time (h:mm:ss)") }, singleLine = true)
            Button(
                onClick = {
                    if (parsedDate != null && parsedTime != null) holder.addManualRace(parsedDate, distanceM, parsedTime)
                    date = ""
                    time = ""
                },
                enabled = parsedDate != null && parsedTime != null,
            ) { Text("Add") }
        }
    }
}

private fun LazyListScope.previewItems(plan: GeneratedPlan) {
    item { GeneratorTitle("Preview: ${plan.spec.weeks} weeks from ${plan.spec.startDate}, ${plan.workouts.size} workouts") }
    items(plan.workouts) { workout ->
        val volume =
            when (plan.spec.method.volumeUnit) {
                VolumeUnit.DISTANCE_M -> "${formatOneDecimal(workout.volume / METERS_PER_MILE)} mi"
                VolumeUnit.TIME_SEC -> formatMinSec(workout.volume.roundToLong())
            }
        Text("Week ${workout.weekIndex + 1}  ${workout.date}  ${workout.name}  $volume")
    }
}

@Composable
private fun CreateResultView(result: CreateResult) {
    when (result) {
        is CreateResult.Success -> {
            val applied = if (result.applied) " and applied it" else ""
            Text("Created folder ${result.folderId} with ${result.workoutIds.size} workouts$applied.")
            VerificationReportView(result.report)
        }
        is CreateResult.FolderExists -> GeneratorError("A folder named \"${result.name}\" already exists; choose another plan name.")
        is CreateResult.Failure -> GeneratorError(result.message)
        CreateResult.Busy -> GeneratorError("Another write for this athlete is still running.")
        // The holder turns this into the replace dialog and never stores it as a result.
        is CreateResult.NeedsReplaceConfirmation -> Unit
    }
}

@Composable
private fun LabelledField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    error: String?,
) {
    Column {
        OutlinedTextField(value, onChange, label = { Text(label) }, isError = error != null, singleLine = true)
        error?.let { GeneratorError(it) }
    }
}

@Composable
private fun <T> Picker(
    label: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label:")
        TextButton(onClick = { expanded = true }) { Text(labelOf(selected)) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(labelOf(option)) }, onClick = {
                    expanded = false
                    onSelect(option)
                })
            }
        }
    }
}

@Composable
private fun GeneratorTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun GeneratorError(text: String) = Text(text, color = MaterialTheme.colorScheme.error)

private fun anchorText(c: AnchorCandidate): String =
    "${c.date}  ${c.source}  ${distanceLabel(c.distanceM)} in ${formatMinSec(c.timeSec.roundToLong())}"

private fun distanceLabel(distanceM: Double): String = RACE_DISTANCE_LABELS[distanceM] ?: "${formatDecimal(distanceM)} m"

private fun dayLabel(day: DayOfWeek): String =
    day.name
        .take(3)
        .lowercase()
        .replaceFirstChar { it.uppercase() }

/** Seconds in `h:mm:ss` or `mm:ss`, or null when [text] is neither or is not positive. */
private fun parseFinishTime(text: String): Double? {
    val parts = text.trim().split(":").map { it.toIntOrNull() ?: return null }
    if (parts.size !in 2..3 || parts.any { it < 0 } || parts.drop(1).any { it >= SECONDS_PER_MINUTE }) return null
    val seconds = parts.fold(0L) { total, part -> total * SECONDS_PER_MINUTE + part }
    return seconds.takeIf { it > 0 }?.toDouble()
}
