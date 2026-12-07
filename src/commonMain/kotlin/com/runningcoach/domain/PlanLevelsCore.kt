package com.runningcoach.domain

/** Read stored levels or derive them from the progression basis for the plan's full weeks. */
internal fun planLevels(
    intent: PlanIntent,
    basis: ProgressionBasis?,
    runsPerWeek: Int,
    method: TrainingMethod,
    easyPace: PaceBand?,
    weekCount: Int,
    leadInWeeks: Int,
): WeekLevels? {
    intent.levels?.let { return it }
    val current = basis?.currentVolume ?: return null
    val step = ProgressionRule.perSessionStep(method.volumeUnit, easyPace?.fastSecPerMi)
    val fullWeeks = (weekCount - leadInWeeks).coerceAtLeast(1)
    return WeekLevels(current, ProgressionRule.levels(current, basis.regainVolume, runsPerWeek, step, fullWeeks))
}
