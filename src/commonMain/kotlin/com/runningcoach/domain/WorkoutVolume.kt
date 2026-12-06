package com.runningcoach.domain

/** Unit a method budgets weekly volume in: metres for Daniels, seconds for Singles. */
enum class VolumeUnit { DISTANCE_M, TIME_SEC }

/**
 * The step's volume in [unit]: its own distance or duration when it has one, else the other converted at its band's
 * midpoint; 0.0 with nothing to convert. Generator and classifier measure weeks with this one estimate. Distance volume
 * is running distance, so a walk ([isWalk]: strides' and hill sprints' walk backs, a Singles session's walks) counts
 * none (QA-24); time volume is time on feet and counts it. With [walksCounted] a walk's distance counts as any other
 * step's: the measure of a plan written before QA-24, and of an external plan.
 */
fun LeafStep.volume(
    unit: VolumeUnit,
    walksCounted: Boolean = false,
): Double {
    if (unit == VolumeUnit.DISTANCE_M && isWalk && !walksCounted) return 0.0
    val pace = pace?.midSecPerMi
    val distance = distanceM
    val duration = durationSec
    return when (unit) {
        VolumeUnit.DISTANCE_M ->
            distance ?: if (duration != null && pace != null) duration / pace * METERS_PER_MILE else 0.0
        VolumeUnit.TIME_SEC ->
            duration?.toDouble() ?: if (distance != null && pace != null) distance / METERS_PER_MILE * pace else 0.0
    }
}

/** Whether this step is a walk, by its label: a walk back or a walk, which is no running distance (QA-24). */
val LeafStep.isWalk: Boolean get() = label?.trim()?.lowercase()?.let { it == StepLabels.WALK_BACK || it == StepLabels.WALK } == true
