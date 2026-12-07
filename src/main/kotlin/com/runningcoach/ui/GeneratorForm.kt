package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.label
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.parseRaceTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Labelled
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.withCurrentDate
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlin.math.roundToLong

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
                detail = "${c.source.label} · ${c.date.format(Dates.dayMonthYear)}",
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
