package com.runningcoach.domain

/**
 * Down weeks (SPEC D3, "Down-week frequency, size and placement"): every [PlanSpec.downWeekEvery] full weeks an easy
 * week at [SHARE] of the full week before it, its long run at most [SHARE] of that week's long run and no hard session
 * (Pfitzinger, Faster Road Racing ch. 2; Advanced Marathoning ch. 3; Daniels' Running Formula ch. 16).
 */
object DownWeeks {
    /** A down week's volume, and its long run's, as a share of the full week before it (SPEC AC 91, 94). */
    const val SHARE = 0.8

    // A Race plan's last down week is full week B − 2: never B − 1 (app default, no book source) or the peak. A Base
    // plan has no peak to rest for, so its cycle runs through B − 1 (app default, no book source); never its last week.
    private const val WEEKS_BEFORE_PEAK = 2
    private const val WEEKS_BEFORE_BASE_END = 1

    // A plan this long or shorter, lead-in included, has no down week (SPEC AC 90).
    private const val MAX_WEEKS_WITHOUT = 8

    // A down week keeps its long run and at least one easy run (SPEC AC 97, 98).
    private const val MIN_RUNS = 2

    /**
     * The full weeks m × (N + 1), m ≥ 1, through B − 2 that [spec] may make down weeks (SPEC AC 88, 89); through F − 1
     * in a Base plan, whose every full week builds and none peaks, so its cycle follows to the end (a 17-week Base plan
     * with N = 3 has weeks 4, 8, 12 and 16); none with down weeks Off, in a plan of 8 weeks or fewer (AC 90) or in a
     * Maintenance plan, which builds no week. The lead-in never counts toward N.
     */
    fun candidates(spec: PlanSpec): List<Int> {
        val every = spec.downWeekEvery ?: return emptyList()
        if (spec.weeks <= MAX_WEEKS_WITHOUT) return emptyList()
        val last = spec.buildWeeks - if (spec.goal.type == PlanType.BASE) WEEKS_BEFORE_BASE_END else WEEKS_BEFORE_PEAK
        return (every + 1..last step every + 1).toList()
    }

    /** A placed down week's [target] volume and the whole units [longCapUnits] its long run may take. */
    internal class Size(
        val target: Double,
        val longCapUnits: Int,
    )

    /**
     * The down weeks of [spec]'s plan, each full week with its [Size]: the [candidates] that neither hold nor follow a
     * [held] week index (AC 96), and whose week before, as [sizeAfter] reads it, can hold one (AC 97).
     */
    internal fun placed(
        spec: PlanSpec,
        held: Set<Int>,
        sizeAfter: (previousFullWeek: Int) -> Size?,
    ): Map<Int, Size> =
        candidates(spec)
            .filter { spec.weekIndex(it) !in held && spec.weekIndex(it) - 1 !in held }
            .mapNotNull { fullWeek -> sizeAfter(fullWeek - 1)?.let { fullWeek to it } }
            .toMap()

    /**
     * The down week after a full week of [previousVolume] whose long run is [previousLong], in whole [unit]s: [SHARE]
     * of the week, its long run at most [SHARE] of [previousLong]. Null when that cannot hold a long run and an easy run
     * of [minimumUnits] each, or the week has no long run (AC 97).
     */
    internal fun size(
        previousVolume: Double,
        previousLong: Double?,
        unit: Double,
        minimumUnits: Int,
    ): Size? {
        val longCap = VolumeMath.wholeUnits(SHARE * (previousLong ?: return null), unit)
        val target = SHARE * previousVolume
        if (longCap < minimumUnits || VolumeMath.wholeUnits(target, unit) < MIN_RUNS * minimumUnits) return null
        return Size(target, longCap)
    }
}
