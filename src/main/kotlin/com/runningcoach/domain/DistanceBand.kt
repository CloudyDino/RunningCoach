package com.runningcoach.domain

/**
 * The standard race distance a race of any length is read as, the one key every per-distance table uses (readiness
 * thresholds and minimum weeks, SPEC AC 154, 159; post-race recovery, AC 122–125): up to a 5K (the mile and the 5K), a
 * 10K, a 15K, a half marathon, or a marathon. A distance between two standard ones takes the longer one's row.
 */
enum class DistanceBand {
    UP_TO_5K,
    TEN_K,
    FIFTEEN_K,
    HALF_MARATHON,
    MARATHON,
    ;

    companion object {
        /** The band of a race of [distanceM] metres. */
        fun of(distanceM: Double): DistanceBand =
            when {
                distanceM <= FIVE_K_M -> UP_TO_5K
                distanceM <= TEN_K_M -> TEN_K
                distanceM <= FIFTEEN_K_M -> FIFTEEN_K
                distanceM < MARATHON_M -> HALF_MARATHON
                else -> MARATHON
            }
    }
}
