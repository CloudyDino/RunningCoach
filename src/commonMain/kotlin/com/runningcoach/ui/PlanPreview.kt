package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.domain.FitnessProjectionDay
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.TrainingLoadCalibration
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.PhoneSpacing
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.format

/**
 * The preview card, built as the form is filled in (SPEC AC 114), then the preview's Checks card (SPEC AC 115). Until the
 * plan can be built it teaches: what it has and what it still needs ([previewChecklist]). Create only and Create and
 * apply sit in the card, with why they are disabled beside them ([createBlockedReason]): at its foot while it is short,
 * and under its header once a built preview makes it tall, so they stay in reach; what Create did shows right under
 * them, its receipt offering [onViewCalendar]. In a phone frame they are in [planActionBar] instead.
 */
@Composable
internal fun PreviewCard(
    state: GeneratorState,
    holder: GeneratorActions,
    athleteName: String?,
    onViewCalendar: (() -> Unit)? = null,
) {
    val plan = state.preview
    val units = LocalUnits.current
    val checklist = previewChecklist(state) { distanceLabel(it, units) }
    val actions =
        @Composable {
            // In a phone frame they sit in the bar pinned at the page's foot ([planActionBar]) instead.
            if (!windowClass.compact) CreateActions(state, holder, createBlockedReason(state, checklist), athleteName)
            // What Create did shows right under its buttons, never below the preview (QA-8).
            state.result?.let { CreateResultView(it, athleteName, state.replaced, state.renamedTo, onViewCalendar) }
        }
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Preview",
            plan?.let {
                "${it.spec.startDate.format(
                    Dates.dayMonthYear,
                )} – ${it.spec.endDate.format(Dates.dayMonthYear)}"
            },
        )
        (state.validation as? PlanValidation.Blocked)?.let { Notice(it.message, tone = Tone.DANGER) }
        if (plan == null) {
            Text(
                "The preview builds as soon as the plan has what it needs. Nothing is written to intervals.icu until you create it.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Checklist(checklist)
            Hairline()
            actions()
            return@Panel
        }
        actions()
        Hairline()
        // The plan is built either way; the notice says how far below the ceiling it peaks (SPEC AC 60).
        state.warning?.let { warning -> Notice(warning.message { units.volume(plan.spec.method.volumeUnit, it) }, tone = Tone.ATTENTION) }
        PlanPreview(plan, state.selectedWeek, state.workoutLoads, holder::selectWeek)
        if (state.fitnessProjection.isNotEmpty()) {
            Hairline()
            FitnessProjectionView(state.fitnessProjection, state.loadCalibration)
        }
    }
    if (state.checks.isNotEmpty()) ChecksCard(state.checks)
}

@Composable
internal fun FitnessProjectionView(
    days: List<FitnessProjectionDay>,
    calibration: TrainingLoadCalibration?,
) {
    if (days.isEmpty()) return
    val view = fitnessProjectionChartView(days, LocalFormAsPercent.current)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Text("Fitness projection", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        Muted(loadEstimateCaption(calibration))
        FitnessChart(view)
        Text("Form", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        FitnessChart(view.copy(includeFormZonesInText = true), series = fitnessChartSeries(formOnly = true))
    }
}

internal fun fitnessProjectionChartView(
    days: List<FitnessProjectionDay>,
    formAsPercent: Boolean,
): FitnessView {
    val anchorDate = days.first().date
    return FitnessView(
        today = anchorDate,
        days = days.map { FitnessDay(it.date, it.fitness, it.fatigue) },
        anchorLabel = "Start",
        projectionLabel = "Estimated",
        formAsPercent = formAsPercent,
        showProjectionLabels = false,
        dashProjected = false,
        regularXAxisTicks = true,
    )
}

internal fun loadEstimateCaption(calibration: TrainingLoadCalibration?): String =
    if (calibration?.calibrated == true) {
        val error = formatOneDecimal(calibration.medianAbsoluteErrorPercent ?: 0.0)
        "Load calibrated from ${calibration.sampleCount} recent runs · in-sample median error $error%."
    } else {
        "Uncalibrated pace-load estimate · fewer than three recent runs with load data."
    }

/**
 * Create only and the primary Create and apply, with a muted line before them: [reason] while they cannot write, else
 * what Create and apply adds to [athleteName]'s calendar. While a field has an error they still take a press, which
 * writes nothing and shows every error ([GeneratorState.createPressable]); the create and apply logic and its replace
 * review are the holder's.
 */
@Composable
private fun CreateActions(
    state: GeneratorState,
    holder: GeneratorActions,
    reason: String?,
    athleteName: String?,
) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Muted(reason ?: "\"Create and apply\" also puts it on ${athleteName ?: "the athlete"}'s calendar.", Modifier.weight(1f))
        AppButton("Create only", { holder.createOnly() }, enabled = state.createPressable)
        AppButton(
            "Create and apply",
            { holder.createAndApply() },
            kind = ButtonKind.PRIMARY,
            enabled = state.createPressable,
            busy = state.writing,
        )
    }
}

/**
 * Create only and Create and apply pinned at the foot of the Plan page in a phone frame, above the bottom bar (PLAN
 * phase 5), so Create and apply is in reach without scrolling: why they can't write yet ([createBlockedReason]), else the
 * preview's size, over the two buttons side by side. They are the preview card's own buttons, pressed the same way, so
 * Create and apply still opens the review before anything is written. Null outside a phone frame.
 */
@Composable
internal fun planActionBar(
    state: GeneratorState,
    holder: GeneratorActions,
): (@Composable () -> Unit)? {
    if (!windowClass.compact) return null
    return { PlanActionBar(state, holder) }
}

@Composable
private fun PlanActionBar(
    state: GeneratorState,
    holder: GeneratorActions,
) {
    val units = LocalUnits.current
    val reason = createBlockedReason(state, previewChecklist(state) { distanceLabel(it, units) })
    val line = reason ?: state.preview?.let { "${countOf(it.spec.weeks, "week")} · ${countOf(it.workouts.size, "run")}" }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Hairline(color = MaterialTheme.colorScheme.outline)
        Column(
            Modifier.padding(horizontal = PhoneSpacing.page, vertical = Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            line?.let { Muted(it, maxLines = 2) }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton("Create only", { holder.createOnly() }, Modifier.weight(1f), enabled = state.createPressable)
                AppButton(
                    "Create and apply",
                    { holder.createAndApply() },
                    Modifier.weight(1f),
                    kind = ButtonKind.PRIMARY,
                    enabled = state.createPressable,
                    busy = state.writing,
                )
            }
        }
    }
}
