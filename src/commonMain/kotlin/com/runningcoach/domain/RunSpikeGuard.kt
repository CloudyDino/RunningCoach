package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** A completed or planned run measured in the plan's distance or duration unit. */
data class RunVolume(
    val date: LocalDate,
    val volume: Double,
)

/** The rolling single-run limit shared by generation, analysis, verification, and move checks. */
object RunSpikeGuard {
    const val LOOKBACK_DAYS = 30
    const val LIMIT = 1.3

    /**
     * Whether the plan generator applies the guard. Only a test turns it off, to build the plans the app built before the
     * guard and compare them with what it builds now.
     */
    internal var generating = true

    /** The largest comparable run in the 30 calendar days before [date], null when that window has no run. */
    fun recentLongest(
        date: LocalDate,
        runs: Iterable<RunVolume>,
    ): Double? {
        val from = date.minus(LOOKBACK_DAYS, DateTimeUnit.DAY)
        return runs
            .asSequence()
            .filter { it.date >= from && it.date < date && it.volume.isFinite() && it.volume > 0.0 }
            .maxOfOrNull { it.volume }
    }

    /** The maximum allowed [volume] on [date], or null when the window has no reference run. */
    fun limit(
        date: LocalDate,
        runs: Iterable<RunVolume>,
    ): Double? = recentLongest(date, runs)?.times(LIMIT)

    /** Whether [volume] is within the 1.3× limit, with only numerical slack. */
    fun passes(
        date: LocalDate,
        volume: Double,
        runs: Iterable<RunVolume>,
    ): Boolean = limit(date, runs)?.let { volume <= it + VolumeMath.VOLUME_EPSILON } ?: true

    /** Whether each of [runs], in date order, is within the limit after [history] and the runs of [runs] before it. */
    fun keeps(
        runs: List<RunVolume>,
        history: List<RunVolume>,
    ): Boolean = firstOver(runs, history) == null

    /**
     * The limit of the first of [runs], in date order, that passes it after [history] and the runs of [runs] before it;
     * null when every run keeps its limit.
     */
    fun firstOver(
        runs: List<RunVolume>,
        history: List<RunVolume>,
    ): Double? {
        val seen = history.toMutableList()
        for (run in runs.sortedBy { it.date }) {
            val limit = limit(run.date, seen)
            if (limit != null && run.volume > limit + VolumeMath.VOLUME_EPSILON) return limit
            seen += run
        }
        return null
    }

    /** Completed history usable by a plan, in its method's unit, before [today]. */
    fun history(
        activities: List<RunActivity>,
        today: LocalDate,
        unit: VolumeUnit,
    ): List<RunVolume> {
        val from = today.minus(LOOKBACK_DAYS, DateTimeUnit.DAY)
        return activities.mapNotNull { activity ->
            val date = activity.startDateLocal.date
            if (!countsForVolume(activity) || date < from || date >= today) return@mapNotNull null
            val volume =
                when (unit) {
                    VolumeUnit.DISTANCE_M -> activity.distanceM
                    VolumeUnit.TIME_SEC -> activity.movingTimeSec?.toDouble()
                }
            volume?.takeIf { it.isFinite() && it > 0.0 }?.let { RunVolume(date, it) }
        }
    }

    /** A Post-race plan's completed race is comparable in distance plans; Singles needs its moving duration. */
    fun withPostRace(
        runs: List<RunVolume>,
        intent: PlanIntent,
        unit: VolumeUnit,
    ): List<RunVolume> =
        if (unit == VolumeUnit.DISTANCE_M && intent.recoveryFrom != null && intent.recoveryDistanceM != null) {
            runs + RunVolume(intent.recoveryFrom, intent.recoveryDistanceM)
        } else {
            runs
        }
}
