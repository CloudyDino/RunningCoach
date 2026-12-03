package com.runningcoach.domain

/**
 * Writes steps as intervals.icu workout text, honouring the silent-failure traps in `R/AGENTS.md` §8: whole
 * seconds instead of fractional minutes, a pace target on every step but a timed stride or hill sprint, the label
 * before the amount, and `km` for metric distances (`5000m` parses as minutes, `5k` not at all).
 */
object WorkoutEncoder {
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

    /**
     * `- [<label> ]<amount> <fast>/mi-<slow>/mi Pace intensity=<wire>`; throws for a step with no amount, or no pace
     * unless it is a stride or hill sprint ([WorkoutClassifier.mayOmitPace]), which is written without its target.
     * The step's band and intensity are written as given: the generator, which knows the bands, gives every
     * recovery step the REST band and [StepIntensity.REST] (AC 141). [amount] lets an edit keep a step's
     * original amount text.
     */
    fun encodeLeaf(
        step: LeafStep,
        amount: String = amount(step),
    ): String {
        val pace = step.pace
        require(pace != null || WorkoutClassifier.mayOmitPace(step)) { "Step '${step.label}' has no pace target" }
        val parts =
            listOfNotNull(
                step.label?.takeIf { it.isNotBlank() },
                amount,
                pace?.wireText(),
                pace?.let { "Pace" },
                "intensity=${step.intensity.wire}",
            )
        return "- " + parts.joinToString(" ")
    }

    /** The step's distance in its unit when it has one, else its duration as whole minutes (from 2 min) or whole seconds. */
    fun amount(step: LeafStep): String {
        val amount = step.statedAmount
        return when {
            amount is StepAmount.Distance && amount.unit == DistanceUnit.MI -> "${formatDecimal(amount.meters / METERS_PER_MILE)}mi"
            amount is StepAmount.Distance && amount.unit == DistanceUnit.KM -> "${formatDecimal(amount.meters / METERS_PER_KM)}km"
            amount !is StepAmount.Time -> throw IllegalArgumentException("Step '${step.label}' has no duration or distance")
            else -> timeAmount(amount.seconds)
        }
    }

    /**
     * [step]'s amount as a suggestion's panes show it, alike in both: [amount], a distance with at least one decimal
     * (`4.0mi`, `3.6mi`, `2.33mi`) as titles state it. Display only; text is written with [amount].
     */
    fun shownAmount(step: LeafStep): String {
        val written = amount(step)
        if (step.statedAmount !is StepAmount.Distance || '.' in written) return written
        val unit = written.takeLastWhile { it.isLetter() }
        return "${written.removeSuffix(unit)}.0$unit"
    }

    private fun timeAmount(seconds: Int): String =
        if (seconds >= MIN_MINUTES_AMOUNT_SEC && seconds % SECONDS_PER_MINUTE == 0) "${seconds / SECONDS_PER_MINUTE}m" else "${seconds}s"
}
