package com.runningcoach.domain

import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/** Step labels whose meaning the title deriver reads back from a parsed workout; plans must write exactly these. */
object StepLabels {
    const val LONG = "long"
    const val RACE = "race"
    const val STRIDES = "strides"
    const val T = "T"
    const val I = "I"
    const val R = "R"
    const val SUB_T = "sub-T"
}

/**
 * Derives a workout title from its parsed steps, ported from `R/scripts/plan_naming.py`. A title reads
 * `<volume> + <feature>` with an additive `+`, so the volume is only the easy, non-repeat portion; the
 * repeat-inclusive [WorkoutDoc.totalDistanceM] is never used. Idempotent: deriving with its own output as
 * the current name returns that output.
 */
object TitleDeriver {
    private const val BASE_EASY = "Easy"
    private const val BASE_LONG = "Long Run"
    private const val BASE_RACE = "Race"

    // Hand-written race titles are upper-case (`RACE ...`); generated ones carry a race-labelled step.
    private const val RACE_NAME_MARKER = "RACE"

    // Absorbs intervals.icu's float error converting mi to m; a 1 mi rep (9 m off a round 100) stays in miles.
    private const val METRIC_REP_TOLERANCE_M = 2.0
    private const val METRIC_REP_ROUNDING_M = 100.0
    private const val SECONDS_PER_MINUTE = 60

    private val WORK_KINDS =
        mapOf(
            StepLabels.T to "Threshold",
            StepLabels.I to "Interval",
            StepLabels.R to "Repetition",
            StepLabels.SUB_T to "Sub-T",
        ).mapKeys { it.key.lowercase() }
    private val STRIDE_TAGS = setOf("stride", StepLabels.STRIDES)
    private val HILL_SPRINT_TAGS = setOf("hill sprint", "hill sprints")
    private val TRAILING_VOLUME = Regex("""\s+\d+(?:\.\d+)?\s*(?:mi|min)$""")

    fun derive(
        doc: WorkoutDoc,
        currentName: String?,
        style: TitleStyle,
    ): String {
        val base = currentName?.replace(TRAILING_VOLUME, "")?.trim()?.ifEmpty { null } ?: defaultBase(doc)
        featureTitle(doc, style)?.let { return it }
        if (RACE_NAME_MARKER in base || doc.leaves().any { tag(it) == StepLabels.RACE }) return base
        val leaves = doc.leaves()
        return when (style) {
            TitleStyle.DISTANCE -> "$base ${oneDecimal(leaves.sumOf { it.distanceM ?: 0.0 } / METERS_PER_MILE)} mi"
            TitleStyle.MINUTES -> "$base ${(leaves.sumOf { it.durationSec ?: 0 }.toDouble() / SECONDS_PER_MINUTE).roundToInt()} min"
        }
    }

    private fun defaultBase(doc: WorkoutDoc): String {
        val tags = doc.leaves().map(::tag)
        return when {
            StepLabels.RACE in tags -> BASE_RACE
            StepLabels.LONG in tags -> BASE_LONG
            else -> BASE_EASY
        }
    }

    /** Title for a repeat session, strides/hill-sprint run or embedded threshold touch; null for a plain run. */
    private fun featureTitle(
        doc: WorkoutDoc,
        style: TitleStyle,
    ): String? {
        for (block in doc.steps.filterIsInstance<RepeatBlock>()) {
            val work = block.steps.firstOrNull { it.intensity == StepIntensity.INTERVAL }
            val kind = work?.let { WORK_KINDS[tag(it)] }
            if (work != null && kind != null) {
                val reps = if (block.reps == 1) "" else "${block.reps} x "
                return "$reps${repAmount(work, style)} @ $kind"
            }
            when (block.steps.firstOrNull()?.let(::tag)) {
                in STRIDE_TAGS -> return "$BASE_EASY ${oneDecimal(easyMiles(doc))} mi + ${block.reps} Strides"
                in HILL_SPRINT_TAGS -> return "$BASE_EASY ${oneDecimal(easyMiles(doc))} mi + ${block.reps} Hill Sprints"
            }
        }
        // A single threshold rep inside an easy run; threshold inside a repeat block is handled above.
        val touch = doc.steps.filterIsInstance<LeafStep>().firstOrNull { tag(it) == StepLabels.T.lowercase() }
        return touch?.let { "$BASE_EASY ${oneDecimal(easyMiles(doc, it))} mi + ${minutesText(it.durationSec ?: 0)} Threshold" }
    }

    /** Distance of the top-level steps outside repeat blocks, minus [exclude]: the number before a title's `+`. */
    private fun easyMiles(
        doc: WorkoutDoc,
        exclude: LeafStep? = null,
    ): Double =
        doc.steps
            .filterIsInstance<LeafStep>()
            .filter { it !== exclude }
            .sumOf { it.distanceM ?: 0.0 } / METERS_PER_MILE

    /** One rep's work: its duration in a minutes-budget plan, else its distance (round metric reps in metres). */
    private fun repAmount(
        work: LeafStep,
        style: TitleStyle,
    ): String {
        val distance = work.distanceM
        if (style == TitleStyle.MINUTES || distance == null || distance == 0.0) return minutesText(work.durationSec ?: 0)
        val nearest = round(distance / METRIC_REP_ROUNDING_M) * METRIC_REP_ROUNDING_M
        return if (abs(distance - nearest) < METRIC_REP_TOLERANCE_M) {
            "${nearest.toLong()} m"
        } else {
            "${formatDecimal(distance / METERS_PER_MILE)} mi"
        }
    }

    private fun minutesText(seconds: Int): String {
        val m = seconds / SECONDS_PER_MINUTE
        val s = seconds % SECONDS_PER_MINUTE
        return if (s == 0) "$m min" else "$m:${s.toString().padStart(2, '0')} min"
    }

    private fun tag(step: LeafStep): String =
        step.label
            .orEmpty()
            .trim()
            .lowercase()

    private fun oneDecimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
}
