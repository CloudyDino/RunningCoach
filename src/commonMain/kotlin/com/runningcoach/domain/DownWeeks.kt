package com.runningcoach.domain

/**
 * Down weeks (SPEC D3, "Down-week frequency, size and placement"): every [PlanSpec.downWeekEvery] full weeks an easy
 * week at [SHARE] of the full week before it, its long run at most [SHARE] of that week's long run and no hard session
 * (Pfitzinger, Faster Road Racing ch. 2; Advanced Marathoning ch. 3; Daniels' Running Formula ch. 16).
 */
object DownWeeks {
    /** A down week's volume, and its long run's, as a share of the full week before it (SPEC AC 91, 94). */
    const val SHARE = DOWN_WEEK_SHARE

    /**
     * The full weeks m × (N + 1), m ≥ 1, through B − 2 that [spec] may make down weeks (SPEC AC 88, 89); through F − 1
     * in a Base plan, whose every full week builds and none peaks, so its cycle follows to the end (a 17-week Base plan
     * with N = 3 has weeks 4, 8, 12 and 16); none with down weeks Off, in a plan of 8 weeks or fewer (AC 90) or in a
     * Maintenance plan, which builds no week. The lead-in never counts toward N.
     */
    fun candidates(spec: PlanSpec): List<Int> = downWeekCandidates(spec.downWeekEvery, spec.weeks, spec.buildWeeks, spec.goal.type)

    /**
     * The down weeks of [spec]'s plan, each full week with its [DownWeekSize]: the [candidates] that neither hold nor follow a
     * [held] week index (AC 96), and whose week before, as [sizeAfter] reads it, can hold one (AC 97).
     */
    internal fun placed(
        spec: PlanSpec,
        held: Set<Int>,
        sizeAfter: (previousFullWeek: Int) -> DownWeekSize?,
    ): Map<Int, DownWeekSize> = eligible(spec, held).mapNotNull { fullWeek -> sizeAfter(fullWeek - 1)?.let { fullWeek to it } }.toMap()

    /** The [candidates] that neither hold nor follow a [held] week index (AC 96): those [placed] sizes. */
    internal fun eligible(
        spec: PlanSpec,
        held: Set<Int>,
    ): List<Int> = candidates(spec).filter { spec.weekIndex(it) !in held && spec.weekIndex(it) - 1 !in held }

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
    ): DownWeekSize? = downWeekSize(previousVolume, previousLong, unit, minimumUnits)
}
