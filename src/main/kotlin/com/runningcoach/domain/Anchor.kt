package com.runningcoach.domain

import java.time.LocalDate
import kotlin.math.abs

enum class AnchorSource { RACE, HARD_EFFORT, MANUAL }

/** A race-quality effort that can set the athlete's VDOT; [activityId] is null for a manual result. */
data class AnchorCandidate(
    val source: AnchorSource,
    val date: LocalDate,
    val distanceM: Double,
    val timeSec: Double,
    val activityId: String?,
)

/**
 * Picks the fitness anchor from races, user-marked hard efforts and manual results only; easy-run pace is never
 * an anchor (`R/AGENTS.md` "Anchoring rules").
 */
object AnchorSelector {
    const val LOOKBACK_WEEKS = 26
    val STANDARD_DISTANCES_M = listOf(METERS_PER_MILE, 5000.0, 10000.0, 15000.0, 21097.5, 42195.0)

    private const val RECOVERY_INTERVAL_TYPE = "RECOVERY"
    private const val NORMALISE_TOLERANCE = 0.05

    /** Candidates dated within the lookback window ending [today], newest first. */
    fun candidates(
        activities: List<RunActivity>,
        hardEffortIds: Set<String>,
        manual: List<ManualRaceResult>,
        today: LocalDate,
    ): List<AnchorCandidate> {
        val oldest = today.minusWeeks(LOOKBACK_WEEKS.toLong())
        // Redacted or manual-entry activities can lack a distance or moving time; they measure nothing.
        val fromActivities =
            activities
                .filter { it.race || it.id in hardEffortIds }
                .filter { (it.distanceM ?: 0.0) > 0.0 && (it.movingTimeSec ?: 0) > 0 }
                .map(::stripRecoveries)
        val fromManual = manual.map { AnchorCandidate(AnchorSource.MANUAL, it.date, it.distanceM, it.timeSec, null) }
        return (fromActivities + fromManual)
            .filter { !it.date.isBefore(oldest) && !it.date.isAfter(today) }
            .sortedByDescending { it.date }
    }

    fun defaultAnchor(candidates: List<AnchorCandidate>): AnchorCandidate? = candidates.maxByOrNull { it.date }

    /** The effort with embedded recoveries removed: a standing recovery inside an activity is not race time. */
    fun stripRecoveries(activity: RunActivity): AnchorCandidate {
        val recoveries = activity.intervals.filter { it.type == RECOVERY_INTERVAL_TYPE }
        return AnchorCandidate(
            source = if (activity.race) AnchorSource.RACE else AnchorSource.HARD_EFFORT,
            date = activity.startDateLocal.toLocalDate(),
            distanceM = requireNotNull(activity.distanceM) - recoveries.sumOf { it.distanceM },
            timeSec = requireNotNull(activity.movingTimeSec).toDouble() - recoveries.sumOf { it.elapsedTimeSec },
            activityId = activity.id,
        )
    }

    /** Rescales an effort within 5% of a standard race distance to that distance (`t_norm = t_raw × standard / actual`). */
    fun normalise(c: AnchorCandidate): AnchorCandidate {
        val standard =
            STANDARD_DISTANCES_M.firstOrNull { abs(c.distanceM - it) <= NORMALISE_TOLERANCE * it }
                ?: return c
        return c.copy(distanceM = standard, timeSec = c.timeSec * standard / c.distanceM)
    }

    fun anchorVdot(c: AnchorCandidate): Double = normalise(c).let { Vdot.vdot(it.distanceM, it.timeSec) }
}
