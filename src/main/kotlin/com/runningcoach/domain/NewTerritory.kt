package com.runningcoach.domain

/**
 * The plan builder's non-blocking notice when [reachedPeak] is above both [cap], [NewTerritory.CAP_FACTOR] × the
 * athlete's biggest week of the past year, [peakWeek], and [currentVolume]. Volumes are in the method's unit;
 * [message] shows them in the user's.
 */
data class NewTerritoryWarning(
    val reachedPeak: Double,
    val peakWeek: Double,
    val cap: Double,
    val currentVolume: Double,
) {
    /** The notice, each volume shown by [volume]. */
    fun message(volume: (Double) -> String): String =
        "This plan peaks at ${volume(reachedPeak)}, above ${formatDecimal(NewTerritory.CAP_FACTOR)} × your biggest week in the " +
            "past year (${volume(peakWeek)} → cap ${volume(cap)}) and your current volume (${volume(currentVolume)}). Going well " +
            "beyond your usual weekly distance adds injury risk even on a gradual ramp; the plan holds each new level " +
            "${ProgressionRule.BUILD_HOLD_WEEKS} weeks."
}

/**
 * Volume above the athlete's biggest week of the past year ([ProgressionBasis.peakWeek]), new territory (DOMAIN "New
 * territory"): the default target stops at [CAP_FACTOR] × that week, and each level above it is held
 * [ProgressionRule.BUILD_HOLD_WEEKS] weeks. Both hold only for a plan that builds to its ceiling
 * ([PlanType.buildsToCeiling]) and an athlete with history.
 */
object NewTerritory {
    /** Most a new cycle's peak may rise over the last one's: 50% (Hudson, Run Faster). */
    const val CAP_FACTOR = 1.5

    /** The biggest week [spec]'s plan is held to; null without history or for a plan that builds to no ceiling. */
    fun peakWeek(spec: PlanSpec): Double? = spec.basis.peakWeek?.takeIf { spec.goal.type.buildsToCeiling }

    /**
     * The ceiling a blank field stands for: [safeRampPeak], held to [CAP_FACTOR] × [spec]'s [peakWeek] but never below
     * its current volume, so the default never cuts the volume the athlete runs now.
     */
    fun defaultCeiling(
        spec: PlanSpec,
        safeRampPeak: Double,
    ): Double = peakWeek(spec)?.let { minOf(safeRampPeak, cap(it, spec.currentVolume)) } ?: safeRampPeak

    /** The most new territory allows: [CAP_FACTOR] × [peakWeek], but never below [currentVolume]. */
    fun cap(
        peakWeek: Double,
        currentVolume: Double,
    ): Double = maxOf(peakWeek * CAP_FACTOR, currentVolume)

    /**
     * The notice for [plan] when its actually reached peak is above both [CAP_FACTOR] × its [peakWeek] and its current
     * volume by more than [ProgressionRule.roundingTolerance]; else null. A typed ceiling alone does not raise one.
     */
    fun warning(plan: GeneratedPlan): NewTerritoryWarning? {
        val spec = plan.spec
        val peakWeek = peakWeek(spec) ?: return null
        val reachedPeak = plan.weeks.maxOfOrNull { it.volume } ?: return null
        if (reachedPeak <= cap(peakWeek, spec.currentVolume) + ProgressionRule.roundingTolerance(spec.method.volumeUnit)) return null
        return NewTerritoryWarning(reachedPeak, peakWeek, peakWeek * CAP_FACTOR, spec.currentVolume)
    }

    /**
     * The first full week of [plan]'s build that rises from a level above the biggest week before that level was held
     * [ProgressionRule.BUILD_HOLD_WEEKS] weeks; null when none does, or without a [peakWeek]. Judged on the levels its intent
     * stores, capped by the ceiling: the weekly targets the plan builds to, as rule 1 holds it to them.
     */
    fun shortHoldWeek(plan: GeneratedPlan): Int? {
        val spec = plan.spec
        val peakWeek = peakWeek(spec) ?: return null
        val tolerance = ProgressionRule.roundingTolerance(spec.method.volumeUnit)
        val levels =
            plan.intent.levels
                ?.weeks
                .orEmpty()
        val targets = levels.take(spec.buildWeeks).map { minOf(it, spec.volumeCeiling) }
        var held = 1
        for (w in 1 until targets.size) {
            if (targets[w] <= targets[w - 1] + tolerance) {
                held++
                continue
            }
            if (targets[w - 1] > peakWeek && held < ProgressionRule.BUILD_HOLD_WEEKS) return w + 1
            held = 1
        }
        return null
    }
}
