package com.runningcoach.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.semantics.Role
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FitnessStartSource
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.label
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.parseRaceTime
import com.runningcoach.ui.components.AdaptiveSheet
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.TouchTarget
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlin.math.roundToLong

/**
 * The plan form: plan type, method, the type's fields, days, ceiling, notes, fitness anchor and hard efforts. In a phone
 * frame ([WindowClass.compact]) its parts are sections that fold to a one-line summary ([FormSection]), Basics open,
 * a section with an error always open; the hard efforts open in a full-screen list ([HardEffortsSheet]).
 */
@Composable
internal fun FormCard(
    state: GeneratorState,
    holder: GeneratorActions,
) {
    val errors = state.shownErrors
    val units = LocalUnits.current
    val compact = windowClass.compact
    val availabilityErrors = listOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK, PlanRequestValidator.FIELD_LONG_RUN_DAY)
    val volumeErrors =
        listOf(
            GeneratorFields.CURRENT_VOLUME,
            GeneratorFields.RECENT_LONGEST_RUN,
            PlanRequestValidator.FIELD_VOLUME_CEILING,
        )
    Panel(Modifier.fillMaxWidth(), spacing = Spacing.xl) {
        FormSection(
            compact,
            "Basics",
            "${state.planType.displayName} · ${state.method.displayName}",
            initiallyOpen = true,
            forceOpen = errors.keys.any { it !in availabilityErrors && it !in volumeErrors },
            first = true,
        ) {
            PlanTypeSelector(state, holder)
            Labelled("Method") {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    MethodId.entries.forEach { method ->
                        OptionCard(
                            method.displayName,
                            state.method == method,
                            { holder.setMethod(method) },
                            detail = METHOD_DETAILS[method],
                        )
                    }
                }
            }
            PlanTypeFields(state, holder)
            PlanNoticeRows(state, holder)
        }
        FormSection(
            compact,
            "Availability",
            "${countOf(state.runsPerWeek, "run")} a week · long run ${dayName(state.longRunDay)}",
            forceOpen = availabilityErrors.any { it in errors },
        ) {
            Labelled("Runs per week and available days", error = errors[PlanRequestValidator.FIELD_RUNS_PER_WEEK]) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.l),
                    verticalArrangement = Arrangement.spacedBy(Spacing.m),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Stepper(state.runsPerWeek, 1, DayOfWeek.entries.size, holder::setRunsPerWeek)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                        verticalArrangement = Arrangement.spacedBy(Spacing.s),
                    ) {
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
        }
        FormSection(compact, "Volume", volumeSummary(state, units), forceOpen = volumeErrors.any { it in errors }) {
            VolumeFields(state, holder)
        }
        if (!compact) Hairline()
        val estimate = state.selectedAnchor?.takeIf { state.anchorEstimated }
        FormSection(
            compact,
            "Fitness anchor",
            state.selectedAnchor?.let {
                "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(it))}" +
                    if (state.anchorProjected) " · Projected" else ""
            } ?: "None yet",
        ) {
            if (!compact) Text("Fitness anchor", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
            when {
                state.candidates.isNotEmpty() -> Unit
                estimate != null -> Notice(estimatedAnchorText(estimate, state.typicalEasyPace, units))
                else -> Muted(PlanRequestValidator.NO_ANCHOR_MESSAGE)
            }
            state.projectedFigures?.projectedAnchor?.let { projected ->
                OptionCard(
                    "Projected fitness anchor",
                    state.selectedAnchor == projected,
                    { holder.selectAnchor(projected) },
                    detail =
                        "After ${countOf(state.projectedFigures.qualityWeeks, "planned quality week")} at your current VDOT",
                    trailing = "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(projected))} · Projected",
                )
            }
            state.candidates.forEach { c ->
                OptionCard(
                    "${distanceLabel(c.distanceM, units)} · ${formatDuration(c.timeSec.roundToLong())}",
                    c == state.selectedAnchor,
                    { holder.selectAnchor(c) },
                    detail = "${c.source.label} · ${c.date.format(Dates.dayMonthYear)}",
                    trailing = "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(c))}",
                )
                // A ticked run as slow as the athlete's easy running would set every pace too slow (QA-1).
                val run = state.recentRuns.firstOrNull { it.id == c.activityId }
                if (AnchorSelector.looksEasy(
                        c,
                        state.typicalEasyPace,
                        run,
                    )
                ) {
                    Notice(AnchorSelector.LOOKS_EASY_WARNING, tone = Tone.ATTENTION)
                }
            }
            ManualRaceForm(holder)
        }
        FormSection(
            compact,
            "Starting fitness",
            startingFitnessSummary(state),
            initiallyOpen = compact,
        ) {
            if (!compact) Text("Starting fitness", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
            FieldRow(
                {
                    Field(
                        "Fitness (CTL)",
                        state.startingFitness,
                        holder::setStartingFitness,
                        error = startingFitnessFieldError(state, Prefill.STARTING_FITNESS, state.startingFitnessValue),
                    )
                },
                {
                    Field(
                        "Fatigue (ATL)",
                        state.startingFatigue,
                        holder::setStartingFatigue,
                        error = startingFitnessFieldError(state, Prefill.STARTING_FATIGUE, state.startingFatigueValue),
                    )
                },
            )
            Muted(startingFitnessSourceText(state))
        }
        if (compact) {
            HardEffortsSheet(state, holder)
        } else {
            Hairline()
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text("Hard efforts", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
                Muted("Tick runs that were races or workouts")
            }
            HardEfforts(state, holder::toggleHardEffort)
        }
    }
}

private fun startingFitnessSummary(state: GeneratorState): String =
    listOfNotNull(
        state.startingFitnessValue?.let { "Fitness ${formatOneDecimal(it)}" },
        state.startingFatigueValue?.let { "Fatigue ${formatOneDecimal(it)}" },
    ).joinToString(" · ").ifBlank { "Not set" }

internal fun startingFitnessSourceText(state: GeneratorState): String {
    if (state.today == null) return "Loading…".takeIf { state.loading }.orEmpty()
    val date = state.startingFitnessDate?.format(Dates.dayMonthYear)
    if (state.startingFitnessSource == null && state.startingFatigueSource == null) return "Edited by you."
    if (state.startingFitnessSource == state.startingFatigueSource) {
        return when (state.startingFitnessSource) {
            FitnessStartSource.PROJECTED -> "Intervals.icu projection for ${date ?: "the day before plan start"}."
            FitnessStartSource.PROJECTED_RUNS ->
                "No exact intervals.icu values for ${date ?: "the day before plan start"}; estimated loads from projected calendar runs carry the latest values forward."
            FitnessStartSource.PROJECTED_RUNS_NO_HISTORY ->
                "No Fitness/Fatigue history; starts at 0 and uses estimated loads from projected calendar runs."
            FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE ->
                "Wellness is unavailable; starts at 0 and uses estimated loads from projected calendar runs."
            FitnessStartSource.TODAY -> "Today's intervals.icu values."
            FitnessStartSource.DECAYED ->
                "No projection for ${date ?: "the start date"}; the latest known values are decayed assuming no training."
            FitnessStartSource.NO_HISTORY -> "No Fitness/Fatigue history; starting at 0."
            FitnessStartSource.UNAVAILABLE -> "Wellness is unavailable; starting at 0."
            null -> "Edited by you."
        }
    }

    fun source(source: FitnessStartSource?): String =
        when (source) {
            FitnessStartSource.PROJECTED -> "projected"
            FitnessStartSource.PROJECTED_RUNS -> "carried forward with projected-run loads"
            FitnessStartSource.PROJECTED_RUNS_NO_HISTORY -> "started at 0 with projected-run loads"
            FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE -> "unavailable; started at 0 with projected-run loads"
            FitnessStartSource.TODAY -> "from today"
            FitnessStartSource.DECAYED -> "decayed with no training"
            FitnessStartSource.NO_HISTORY -> "defaulted to 0"
            FitnessStartSource.UNAVAILABLE -> "unavailable; defaulted to 0"
            null -> "edited"
        }
    return "Fitness ${source(state.startingFitnessSource)} · Fatigue ${source(state.startingFatigueSource)}."
}

internal fun startingFitnessFieldError(
    state: GeneratorState,
    field: Prefill,
    value: Double?,
): String? =
    "Enter a non-negative number.".takeIf {
        state.today != null && field !in state.prefilled && value == null
    }

/**
 * One part of the plan form. At desktop sizes ([compact] false) just its [content], as it always was; in a phone frame a
 * row of [title] and its one-line [summary] that folds [content] away or opens it, at first open when [initiallyOpen],
 * and always while [forceOpen] (an error inside it), so no error hides in a folded section; a hairline parts it from the
 * section before, unless it is the [first].
 */
@Composable
private fun ColumnScope.FormSection(
    compact: Boolean,
    title: String,
    summary: String,
    initiallyOpen: Boolean = false,
    forceOpen: Boolean = false,
    first: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!compact) {
        content()
        return
    }
    var open by remember { mutableStateOf(initiallyOpen) }
    val shown = open || forceOpen
    if (!first) Hairline()
    SectionRow(title, summary, shown, enabled = !forceOpen) { open = !open }
    if (shown) Column(verticalArrangement = Arrangement.spacedBy(Spacing.xl), content = content)
}

/** A folding section's row: [title], its [summary] muted after it, and a chevron; a whole touch target. */
@Composable
private fun SectionRow(
    title: String,
    summary: String,
    open: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TouchTarget.min)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Muted(summary, Modifier.weight(1f), maxLines = 1)
        ExpandChevron(open, IconSize.inline)
    }
}

/**
 * The hard efforts in a phone frame: a row saying how many runs are ticked, which opens them as a full-screen list
 * ([AdaptiveSheet]) to tick; Done or ✕ closes it, keeping what was ticked, as each tick takes effect at once.
 */
@Composable
private fun HardEffortsSheet(
    state: GeneratorState,
    holder: GeneratorActions,
) {
    var open by remember { mutableStateOf(false) }
    val ticked = state.hardEffortIds.size
    Hairline()
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TouchTarget.min)
            .clickable(role = Role.Button, onClickLabel = HARD_EFFORTS) { open = true },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Text(HARD_EFFORTS, style = MaterialTheme.typography.titleSmall)
        Muted(if (ticked == 0) "None ticked" else "$ticked ticked", Modifier.weight(1f), maxLines = 1)
        Icon(AppIcons.ChevronRight, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) {
        AdaptiveSheet(
            { open = false },
            HARD_EFFORTS,
            actions = { AppButton("Done", { open = false }, kind = ButtonKind.PRIMARY, fullWidth = true) },
            content = {
                Muted("Tick runs that were races or workouts")
                HardEfforts(state, holder::toggleHardEffort)
            },
            dialog = {},
        )
    }
}

private const val HARD_EFFORTS = "Hard efforts"

/** The volume section's summary: the current weekly volume and, when there is one, the ceiling, in the display unit. */
private fun volumeSummary(
    state: GeneratorState,
    units: Units,
): String {
    val distance = methodFor(state.method).volumeUnit == VolumeUnit.DISTANCE_M
    val perUnit = if (distance) units.metres else SECONDS_PER_MINUTE.toDouble()
    val suffix = if (distance) units.distanceLabel else "min"
    val current = state.currentVolumeText(perUnit).ifBlank { state.currentVolumeHint(perUnit).orEmpty() }
    val longest = state.recentLongestRun.display(perUnit).ifBlank { state.recentLongestRunHint(perUnit).orEmpty() }
    val ceiling = state.ceilingText(perUnit).ifBlank { state.ceilingHint(perUnit).orEmpty() }
    return listOfNotNull(
        current.takeIf { it.isNotBlank() }?.let { "$it $suffix" },
        longest.takeIf { it.isNotBlank() }?.let { "longest $it $suffix" },
        ceiling.takeIf { it.isNotBlank() && ceilingLabel(state.planType) != null }?.let { "ceiling $it" },
    ).joinToString(" → ").ifEmpty { "Not set" }
}

/**
 * The current weekly volume and longest recent run the plan starts from, plus its weekly ceiling, in the display unit
 * (distance plans) or minutes (time plans); the holder converts and keeps typed text. A calendar that could not be read
 * is noted under them.
 */
@Composable
private fun VolumeFields(
    state: GeneratorState,
    holder: GeneratorActions,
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
                error = state.shownErrors[GeneratorFields.CURRENT_VOLUME],
                onBlur = { holder.leave(GeneratorFields.CURRENT_VOLUME) },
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
    Field(
        "Longest recent run",
        state.recentLongestRun.display(perUnit),
        { holder.setRecentLongestRunIn(it, perUnit) },
        placeholder = state.recentLongestRunHint(perUnit),
        suffix = suffix,
        error = state.shownErrors[GeneratorFields.RECENT_LONGEST_RUN],
        onBlur = { holder.leave(GeneratorFields.RECENT_LONGEST_RUN) },
    )
    state.calendarNote?.let { Muted(it) }
    state.projectedFigures?.let { projection ->
        val distance = methodFor(state.method).volumeUnit == VolumeUnit.DISTANCE_M
        val perUnit = if (distance) units.metres else SECONDS_PER_MINUTE.toDouble()
        val suffix = if (distance) units.distanceLabel else "min"
        Notice(projectedStartingNote(projection, perUnit, suffix))
    }
}

/** The accessible note below the starting figures, which names its date and projected VDOT explicitly. */
internal fun projectedStartingNote(
    projection: ProjectedStartingFigures,
    perUnit: Double,
    suffix: String,
): String =
    buildList {
        val date = projection.startDate.format(Dates.dayMonthYear)
        when {
            projection.plannedRuns == 0 ->
                add("No remaining planned runs are on the calendar before $date; starting figures use completed history.")
            projection.usesProjection -> {
                add("Assumes you complete ${countOf(projection.plannedRuns, "planned run")} before $date.")
                val through = projection.coverageThrough?.format(Dates.dayMonthYear) ?: date
                add("Starting figures use projected calendar history through $through; later weeks remain unknown.")
            }
            else -> {
                add(
                    "The calendar covers ${countOf(projection.coverageWeeks, "run week")}; " +
                        "starting figures use completed history until it covers ${Analytics.CURRENT_VOLUME_WEEKS} weeks.",
                )
            }
        }
        projection.basis.recentLongestRun?.let {
            val label = if (projection.usesProjection) "Projected longest recent run" else "Longest recent run"
            add("$label: ${entryText(it, perUnit)} $suffix.")
        }
        projection.projectedAnchor?.let {
            add("Suggested projected VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(it))}.")
        }
    }.joinToString(" ")

/** A hand-entered race result: date, standard distance and finish time (`h:mm:ss` or `m:ss`). */
@Composable
private fun ManualRaceForm(holder: GeneratorActions) {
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
