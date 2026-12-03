package com.runningcoach.domain

/**
 * Down weeks (SPEC D3, "Down-week frequency, size and placement"): every [PlanSpec.downWeekEvery] full weeks an easy
 * week at [SHARE] of the full week before it, its long run at most [SHARE] of that week's long run and no hard session
 * (Pfitzinger, Faster Road Racing ch. 2; Advanced Marathoning ch. 3; Daniels' Running Formula ch. 16).
 */
object DownWeeks {
    /** A down week's volume, and its long run's, as a share of the full week before it (SPEC AC 91, 94). */
    const val SHARE = 0.8

    // The last down week is full week B − 2: never B − 1 (app default, no book source) or the peak.
    private const val WEEKS_BEFORE_PEAK = 2

    /**
     * The full weeks m × (N + 1), m ≥ 1, through B − 2 that [spec] may make down weeks (SPEC AC 88, 89); none with down
     * weeks Off. The lead-in never counts toward N. A race plan of 8 weeks or fewer has B − 2 < N + 1, so none (AC 90).
     */
    fun candidates(spec: PlanSpec): List<Int> {
        val every = spec.downWeekEvery ?: return emptyList()
        return (every + 1..spec.buildWeeks - WEEKS_BEFORE_PEAK step every + 1).toList()
    }
}
