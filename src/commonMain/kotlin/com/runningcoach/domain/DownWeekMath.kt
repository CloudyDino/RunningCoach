package com.runningcoach.domain

private const val MAX_WEEKS_WITHOUT = 8
private const val WEEKS_BEFORE_PEAK = 2
private const val WEEKS_BEFORE_BASE_END = 1
private const val MIN_RUNS = 2

/** The full weeks that may become down weeks, before availability and size constraints. */
internal fun downWeekCandidates(
    every: Int?,
    weeks: Int,
    buildWeeks: Int,
    type: PlanType,
): List<Int> {
    val interval = every ?: return emptyList()
    if (weeks <= MAX_WEEKS_WITHOUT) return emptyList()
    val last = buildWeeks - if (type == PlanType.BASE) WEEKS_BEFORE_BASE_END else WEEKS_BEFORE_PEAK
    return (interval + 1..last step interval + 1).toList()
}

/** The target week volume and the maximum whole units its long run may take. */
internal data class DownWeekSize(
    val target: Double,
    val longCapUnits: Int,
)

internal const val DOWN_WEEK_SHARE = 0.8

/** Null if a down week cannot hold a long run and an easy run at their minimum sizes. */
internal fun downWeekSize(
    previousVolume: Double,
    previousLong: Double?,
    unit: Double,
    minimumUnits: Int,
): DownWeekSize? {
    val longCap = VolumeMath.wholeUnits(DOWN_WEEK_SHARE * (previousLong ?: return null), unit)
    val target = DOWN_WEEK_SHARE * previousVolume
    if (longCap < minimumUnits || VolumeMath.wholeUnits(target, unit) < MIN_RUNS * minimumUnits) return null
    return DownWeekSize(target, longCap)
}
