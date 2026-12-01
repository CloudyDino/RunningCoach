package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Writes steps as intervals.icu workout text, honouring the silent-failure traps in `R/AGENTS.md` §8: whole
 * seconds instead of fractional minutes, a pace target on every step, the label before the amount, and `km`
 * for metric distances (`5000m` parses as minutes, `5k` not at all).
 */
object WorkoutEncoder {
    private const val SECONDS_PER_MINUTE = 60

    // Below this a whole-minute step stays in seconds, so a short recovery reads `60s` rather than `1m`.
    private const val MIN_MINUTES_AMOUNT_SEC = 120
    private const val METERS_PER_KM = 1000.0

    /** Top-level nodes separated by blank lines; a repeat block is its `<N>x` line followed by its step lines. */
    fun encode(steps: List<StepNode>): String =
        steps.joinToString("\n\n") { node ->
            when (node) {
                is LeafStep -> encodeLeaf(node)
                is RepeatBlock -> (listOf("${node.reps}x") + node.steps.map(::encodeLeaf)).joinToString("\n")
            }
        }

    /** `- [<label> ]<amount> <fast>/mi-<slow>/mi Pace intensity=<wire>`; throws for a step with no pace or no amount. */
    fun encodeLeaf(step: LeafStep): String {
        val pace = requireNotNull(step.pace) { "Step '${step.label}' has no pace target" }
        val parts =
            listOfNotNull(
                step.label?.takeIf { it.isNotBlank() },
                amount(step),
                "${formatPace(pace.fastSecPerMi)}/mi-${formatPace(pace.slowSecPerMi)}/mi",
                "Pace",
                "intensity=${step.intensity.wire}",
            )
        return "- " + parts.joinToString(" ")
    }

    /** The step's distance in its unit when it has one, else its duration as whole minutes (from 2 min) or whole seconds. */
    fun amount(step: LeafStep): String {
        val distance = step.distanceM
        val duration = step.durationSec
        return when {
            distance != null && step.distanceUnit == DistanceUnit.MI -> "${formatDecimal(distance / METERS_PER_MILE)}mi"
            distance != null && step.distanceUnit == DistanceUnit.KM -> "${formatDecimal(distance / METERS_PER_KM)}km"
            duration == null -> throw IllegalArgumentException("Step '${step.label}' has no duration or distance")
            duration >= MIN_MINUTES_AMOUNT_SEC && duration % SECONDS_PER_MINUTE == 0 -> "${duration / SECONDS_PER_MINUTE}m"
            else -> "${duration}s"
        }
    }
}

private const val AMOUNT_MAX_DECIMALS = 2

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
internal fun formatDecimal(value: Double): String =
    BigDecimal
        .valueOf(value)
        .setScale(AMOUNT_MAX_DECIMALS, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()
