package com.runningcoach.ui

import androidx.compose.ui.graphics.Color
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlannedWeek
import com.runningcoach.ui.theme.ExtendedColors
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** Each of [plan]'s weeks' phase as the preview's bars show it (SPEC AC 116): the generator's own, a lead-in's Base. */
fun phasesFor(plan: GeneratedPlan): List<PlanPhaseName> = plan.weeks.map { it.phase ?: PlanPhaseName.BASE }

/** Weeks the generator held around away, limited or return-window days. */
internal fun timeOffWeekFlags(plan: GeneratedPlan): List<Boolean> {
    val held = plan.intent.heldWeekIndexes(plan.spec.folderStart.toKotlinLocalDate(), plan.spec.startDate.toKotlinLocalDate())
    return plan.weeks.indices.map { it in held }
}

/**
 * The short label for an empty day held by [plan]'s intent, or null when it is ordinary rest. [volume] formats a
 * limited day's cap in the preview's units.
 */
internal fun timeOffDayLabel(
    plan: GeneratedPlan,
    date: LocalDate,
    volume: (Double) -> String,
): String? {
    val intent = plan.intent
    if (intent.awayStretches.any { date.toKotlinLocalDate() in it.first..it.last }) return "Away"
    if (intent.limitedWeekdays.containsKey(date.toKotlinLocalDate().dayOfWeek) ||
        intent.limitedStretches.any { date.toKotlinLocalDate() in it.first..it.last }
    ) {
        return intent.runCaps?.get(date.toKotlinLocalDate())?.let { "Limited · ≤ ${volume(it)}" } ?: "Limited"
    }
    return null
}

/** A plan phase's bar colour from [colors]: base, build and peak borrow the E, T and I zone colours; taper is the violet data colour. */
internal fun phaseColor(
    phase: PlanPhaseName,
    colors: ExtendedColors,
): Color =
    when (phase) {
        PlanPhaseName.BASE -> colors.zoneE
        PlanPhaseName.BUILD -> colors.zoneT
        PlanPhaseName.PEAK -> colors.zoneI
        PlanPhaseName.TAPER -> colors.data2
    }

/** [week]'s bar colour from [colors]: a down week's is the hairline (SPEC AC 82), every other week's its phase's. */
internal fun weekBarColor(
    week: PlannedWeek,
    colors: ExtendedColors,
): Color = if (week.downWeek) colors.hairline else phaseColor(week.phase ?: PlanPhaseName.BASE, colors)

/** Whether the preview shows the "Down week" legend entry: only when a week is flagged (SPEC AC 101). */
internal fun showsDownWeeks(plan: GeneratedPlan): Boolean = plan.weeks.any { it.downWeek }

internal fun phaseLabel(phase: PlanPhaseName): String =
    when (phase) {
        PlanPhaseName.BASE -> "Base"
        PlanPhaseName.BUILD -> "Build"
        PlanPhaseName.PEAK -> "Peak"
        PlanPhaseName.TAPER -> "Taper"
    }
