package com.runningcoach.ui

import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.StepAmount
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.metricDistanceText
import com.runningcoach.domain.statedAmount
import com.runningcoach.domain.stepDurationText
import com.runningcoach.domain.work

/**
 * One line of a workout's step list: the [zone] of its work, what it is ([label], for example `2 mi warm up` or
 * `2 × 15 min T, 3 min jog`) and its work's [pace] target; [zone] is null only for an empty repeat block.
 */
data class StepRow(
    val zone: Zone?,
    val label: String,
    val pace: String?,
)

/**
 * [doc]'s top-level steps with amounts and paces in [units]: a repeat block is one row, `N ×` its steps, zoned and
 * paced by its [work] step. The calendar drawer and the dashboard's Today card both list steps with it (SPEC AC 104, 109).
 */
fun stepRows(
    doc: WorkoutDoc?,
    units: Units,
): List<StepRow> =
    doc?.steps.orEmpty().map { node ->
        when (node) {
            is LeafStep -> StepRow(WorkoutClassifier.leafZone(node), stepText(node, units), paceText(node, units))
            is RepeatBlock -> {
                val work = node.work
                StepRow(
                    work?.let(WorkoutClassifier::leafZone),
                    "${node.reps} × ${node.steps.joinToString(", ") { stepText(it, units) }}",
                    work?.let { paceText(it, units) },
                )
            }
        }
    }

/**
 * [step]'s amount then its label (`2 mi warm up`, `1 km T`, `20 s strides`); its intensity when it has neither. A
 * distance is in [units], but one written in kilometres stays metric as written; a metric distance is shown as
 * [metricDistanceText] shows it, so in metres only below 1 km.
 */
private fun stepText(
    step: LeafStep,
    units: Units,
): String {
    val amount =
        when (val stated = step.statedAmount) {
            is StepAmount.Distance ->
                if (stated.unit == DistanceUnit.KM || units.distanceUnit == DistanceUnit.KM) {
                    metricDistanceText(stated.meters)
                } else {
                    "${formatDecimal(units.of(stated.meters))} ${units.distanceLabel}"
                }
            is StepAmount.Time -> stepDurationText(stated.seconds)
            null -> null
        }
    val label = step.label?.trim()?.takeIf { it.isNotEmpty() }
    return listOfNotNull(amount, label).joinToString(" ").ifEmpty { step.intensity.wire }
}

private fun paceText(
    step: LeafStep,
    units: Units,
): String? = step.pace?.let { units.paceRange(it.fastSecPerMi, it.slowSecPerMi) }
