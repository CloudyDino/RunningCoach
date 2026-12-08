package com.runningcoach.domain

import kotlin.math.abs
import kotlin.math.round

/**
 * Derives a workout title from its parsed steps, ported from `R/scripts/plan_naming.py`. A title reads
 * `<volume> + <feature>` with an additive `+`, so the volume is only the easy, non-repeat portion, never a
 * repeat-inclusive total; a distance is stated in the plan's unit, miles or kilometres ([distanceFigure], QA-6), and a
 * metric rep as [metricDistanceText] shows it (`400 m`, `1 km`). Idempotent: deriving with its own output as the current
 * name returns that output.
 */
object TitleDeriver {
    private const val BASE_EASY = "Easy"
    private const val BASE_LONG = "Long Run"
    private const val BASE_RACE = "Race"

    // Hand-written race titles are upper-case (`RACE ...`); generated ones carry a race-labelled step.
    private const val RACE_NAME_MARKER = "RACE"

    // Absorbs intervals.icu's float error converting mi to m; a 1 mi rep (9 m off a round 100) stays in the plan's unit.
    private const val METRIC_REP_TOLERANCE_M = 2.0
    private const val METRIC_REP_ROUNDING_M = 100.0

    private val WORK_KINDS =
        mapOf(
            StepLabels.T to "Threshold",
            StepLabels.I to "Interval",
            StepLabels.R to "Repetition",
            StepLabels.SUB_T to "Sub-T",
        )
    private val STRIDE_LABELS = listOf(StepLabels.STRIDE, StepLabels.STRIDES)
    private val HILL_SPRINT_LABELS = listOf(StepLabels.HILL_SPRINT, StepLabels.HILL_SPRINTS)
    private val TRAILING_VOLUME = Regex("""\s+\d+(?:\.\d+)?\s*(?:mi|km|min)$""")

    /** [doc]'s title, a distance stated in [unit]. */
    fun derive(
        doc: WorkoutDoc,
        currentName: String?,
        style: TitleStyle,
        unit: DistanceUnit = DistanceUnit.MI,
    ): String = title(doc, currentName, style, unit, legacy = false)

    /**
     * Whether [name] is [doc]'s title in [unit]: the one [derive] gives, or the one plans written before metric reps of
     * 1 km or more were titled in kilometres gave (`5 x 1000 m @ Interval`, `4 x 0.45 km @ Repetition`), so those
     * plans' titles still match their steps.
     */
    fun matches(
        name: String,
        doc: WorkoutDoc,
        style: TitleStyle,
        unit: DistanceUnit = DistanceUnit.MI,
    ): Boolean = name == derive(doc, null, style, unit) || name == title(doc, null, style, unit, legacy = true)

    private fun title(
        doc: WorkoutDoc,
        currentName: String?,
        style: TitleStyle,
        unit: DistanceUnit,
        legacy: Boolean,
    ): String {
        val base = currentName?.replace(TRAILING_VOLUME, "")?.trim()?.ifEmpty { null } ?: defaultBase(doc)
        featureTitle(doc, style, unit, legacy)?.let { return it }
        if (RACE_NAME_MARKER in base || doc.leaves().any { it.hasLabel(StepLabels.RACE) }) return base
        val leaves = doc.leaves()
        return when (style) {
            TitleStyle.DISTANCE -> "$base ${distance(leaves.sumOf { it.distanceM ?: 0.0 }, unit)}"
            TitleStyle.MINUTES -> "$base ${wholeMinutes(leaves.sumOf { it.durationSec ?: 0 }.toDouble())} min"
        }
    }

    private fun defaultBase(doc: WorkoutDoc): String {
        val leaves = doc.leaves()
        return when {
            leaves.any { it.hasLabel(StepLabels.RACE) } -> BASE_RACE
            leaves.any { it.hasLabel(StepLabels.LONG) } -> BASE_LONG
            else -> BASE_EASY
        }
    }

    /** Title for a repeat session, strides/hill-sprint run or embedded threshold touch; null for a plain run. */
    private fun featureTitle(
        doc: WorkoutDoc,
        style: TitleStyle,
        unit: DistanceUnit,
        legacy: Boolean,
    ): String? {
        for (block in doc.steps.filterIsInstance<RepeatBlock>()) {
            // Only an INTERVAL work step names a feature title.
            val work = block.work?.takeIf { it.intensity == StepIntensity.INTERVAL }
            val kind = work?.let { step -> WORK_KINDS.entries.firstOrNull { step.hasLabel(it.key) }?.value }
            if (work != null && kind != null) {
                val reps = if (block.reps == 1) "" else "${block.reps} x "
                return "$reps${repAmount(work, style, unit, legacy)} @ $kind"
            }
            val first = block.steps.firstOrNull() ?: continue
            val feature =
                when {
                    STRIDE_LABELS.any(first::hasLabel) -> "Strides"
                    HILL_SPRINT_LABELS.any(first::hasLabel) -> "Hill Sprints"
                    else -> null
                }
            if (feature != null) return "$BASE_EASY ${distance(easyDistance(doc), unit)} + ${block.reps} $feature"
        }
        // A single threshold rep inside an easy run; threshold inside a repeat block is handled above.
        val touch = doc.steps.filterIsInstance<LeafStep>().firstOrNull { it.hasLabel(StepLabels.T) }
        return touch?.let { "$BASE_EASY ${distance(easyDistance(doc, it), unit)} + ${stepDurationText(it.durationSec ?: 0)} Threshold" }
    }

    /** [metres] as a title states a run's distance in [unit]: `4.5 mi`, `7.2 km`, `16 km`. */
    private fun distance(
        metres: Double,
        unit: DistanceUnit,
    ): String = "${distanceFigure(metres, unit)} ${unit.label}"

    /** Metres of the top-level steps outside repeat blocks, minus [exclude]: the number before a title's `+`. */
    private fun easyDistance(
        doc: WorkoutDoc,
        exclude: LeafStep? = null,
    ): Double =
        doc.steps
            .filterIsInstance<LeafStep>()
            .filter { it !== exclude }
            .sumOf { it.distanceM ?: 0.0 }

    /**
     * One rep's work: its duration in a minutes-budget plan, else its distance: a round metric rep, or any rep of a
     * kilometre plan, as [metricDistanceText] shows it, others in [unit]. [legacy] gives the title written before, with a
     * round metric rep in metres at any length and other reps in [unit].
     */
    private fun repAmount(
        work: LeafStep,
        style: TitleStyle,
        unit: DistanceUnit,
        legacy: Boolean,
    ): String {
        val distance = work.distanceM
        if (style == TitleStyle.MINUTES || distance == null || distance == 0.0) return stepDurationText(work.durationSec ?: 0)
        val nearest = round(distance / METRIC_REP_ROUNDING_M) * METRIC_REP_ROUNDING_M
        val round = abs(distance - nearest) < METRIC_REP_TOLERANCE_M
        return when {
            legacy && round -> "${nearest.toLong()} m"
            round -> metricDistanceText(nearest)
            unit == DistanceUnit.KM && !legacy -> metricDistanceText(distance)
            else -> "${formatDecimal(distance / unit.metres)} ${unit.label}"
        }
    }
}
