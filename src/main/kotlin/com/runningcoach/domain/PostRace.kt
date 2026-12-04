package com.runningcoach.domain

import java.time.LocalDate

/** The race a Post-race plan recovers from: its [raceDate] and [raceDistanceM] (SPEC AC 122). */
data class RecoveryRace(
    val raceDate: LocalDate,
    val raceDistanceM: Double,
) {
    /** The recovery's last day ([PostRace.lastRecoveryDay]), the plan's last day (SPEC AC 122, 128). */
    val lastRecoveryDay: LocalDate get() = PostRace.lastRecoveryDay(raceDate, raceDistanceM)
}

/**
 * A Post-race request's race: its [raceDate], its [raceDistanceM] and [vRace], the current volume as of race day in the
 * method's unit (SPEC AC 127), null when the caller has none and a typed current volume stands in. A validated plan keeps
 * only the [race]; V_race becomes its current volume.
 */
data class PostRaceInput(
    val raceDate: LocalDate,
    val raceDistanceM: Double,
    val vRace: Double?,
) {
    val race: RecoveryRace get() = RecoveryRace(raceDate, raceDistanceM)
}

/**
 * Recovery after a race, counted in recovery days from day 1, the day after race day (SPEC AC 122–125): 7 days after a
 * mile, 5K or 10K (Pfitzinger, Faster Road Racing ch. 9–10), 14 after a 15K (ch. 11), 35 after a half marathon, the
 * first 5 without running (Hansons Half-Marathon Method ch. 11), and 35 after a marathon, the first 2 without running
 * (Advanced Marathoning ch. 9–12). The half marathon's last 16 days run at 100% of V_race (Hansons Half-Marathon Method
 * ch. 11's build back), and Daniels' strides in the last week (Pfitzinger, Faster Road Racing ch. 9). App defaults (no
 * book source): the 50% then 75% shares of V_race, mapping Daniels' planned-break return (Daniels' Running Formula
 * ch. 9, [GradedReturn]'s shares) onto the recovery; the marathon's 3, 3, 4, 4 and 5 runs a week interpolating Advanced
 * Marathoning's 3 to 5; and no long run.
 */
object PostRace {
    // Hansons Half-Marathon Method ch. 11: back to the full pre-race week.
    private const val FULL_SHARE = 1.00

    /** How a race distance recovers: [restDays] without running, then each band's share through its last day. */
    private class Recovery(
        val restDays: Int,
        val shares: List<Pair<Int, Double>>,
        val runsByWeek: List<Int>? = null,
    ) {
        val days: Int get() = shares.last().first
    }

    private val SHORT = Recovery(0, listOf(4 to GradedReturn.HALF_SHARE, 7 to GradedReturn.THREE_QUARTER_SHARE))
    private val FIFTEEN_K = Recovery(0, listOf(7 to GradedReturn.HALF_SHARE, 14 to GradedReturn.THREE_QUARTER_SHARE))
    private val HALF_MARATHON = Recovery(5, listOf(12 to GradedReturn.HALF_SHARE, 19 to GradedReturn.THREE_QUARTER_SHARE, 35 to FULL_SHARE))
    private val MARATHON =
        Recovery(2, listOf(18 to GradedReturn.HALF_SHARE, 35 to GradedReturn.THREE_QUARTER_SHARE), runsByWeek = listOf(3, 3, 4, 4, 5))

    private fun recovery(distanceM: Double): Recovery =
        when (DistanceBand.of(distanceM)) {
            DistanceBand.UP_TO_5K, DistanceBand.TEN_K -> SHORT
            DistanceBand.FIFTEEN_K -> FIFTEEN_K
            DistanceBand.HALF_MARATHON -> HALF_MARATHON
            DistanceBand.MARATHON -> MARATHON
        }

    /** The recovery's length in days (SPEC AC 122). */
    fun recoveryDays(distanceM: Double): Int = recovery(distanceM).days

    /** Recovery day [day]'s share of V_race (SPEC AC 124); null on a rest day or past the recovery's end. */
    fun share(
        distanceM: Double,
        day: Int,
    ): Double? {
        val recovery = recovery(distanceM)
        if (day <= recovery.restDays) return null
        return recovery.shares.firstOrNull { day <= it.first }?.second
    }

    /** The most runs recovery week [recoveryWeek] (days 7r − 6 to 7r) may hold (SPEC AC 125); null for no limit. */
    fun maxRuns(
        distanceM: Double,
        recoveryWeek: Int,
    ): Int? = recovery(distanceM).runsByWeek?.getOrNull(recoveryWeek - 1)

    /** The last recovery day after a race on [raceDate] (SPEC AC 122). */
    fun lastRecoveryDay(
        raceDate: LocalDate,
        distanceM: Double,
    ): LocalDate = raceDate.plusDays(recoveryDays(distanceM).toLong())
}
