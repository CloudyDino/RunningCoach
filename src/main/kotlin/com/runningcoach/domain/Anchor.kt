package com.runningcoach.domain

import java.time.LocalDate
import kotlin.math.abs

enum class AnchorSource { RACE, HARD_EFFORT, MANUAL }

/** How an anchor's source is shown, and names an anchor that has no activity name of its own. */
val AnchorSource.label: String
    get() =
        when (this) {
            AnchorSource.RACE -> "Race"
            AnchorSource.HARD_EFFORT -> "Hard effort"
            AnchorSource.MANUAL -> "Entered by hand"
        }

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
    val STANDARD_DISTANCES_M = listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M)

    private const val RECOVERY_INTERVAL_TYPE = "RECOVERY"
    private const val NORMALISE_TOLERANCE = 0.05

    /** Running candidates dated within the [LOOKBACK_WEEKS] window ending [today], newest first. */
    fun candidates(
        activities: List<RunActivity>,
        hardEffortIds: Set<String>,
        manual: List<ManualRaceResult>,
        today: LocalDate,
    ): List<AnchorCandidate> {
        val oldest = today.minusWeeks(LOOKBACK_WEEKS.toLong())
        // A race-flagged ride or swim says nothing about running fitness.
        val fromActivities =
            activities
                .filter { it.type in RUN_TYPES && isEffort(it, hardEffortIds) }
                .mapNotNull(::stripRecoveries)
        val fromManual = manual.map { AnchorCandidate(AnchorSource.MANUAL, it.date, it.distanceM, it.timeSec, null) }
        return (fromActivities + fromManual)
            .filter { !it.date.isBefore(oldest) && !it.date.isAfter(today) }
            .sortedByDescending { it.date }
    }

    /** Whether [run] can be an anchor: a race, or a run the athlete marked hard ([hardEffortIds]). */
    fun isEffort(
        run: RunActivity,
        hardEffortIds: Set<String>,
    ): Boolean = run.race || run.id in hardEffortIds

    /**
     * Whether [run] is likely a race or workout, so the plan builder's collapsed hard-efforts list offers it as an anchor
     * (SPEC AC 113, DOMAIN "Pace: Anchor normalisation"): an [isEffort], or a name that hints at a workout
     * ([WORKOUT_NAME]); else, unless its name says it was easy ([EASY_NAME]) or it is shorter than
     * [MIN_EFFORT_DISTANCE_M] or [MIN_EFFORT_TIME_SEC], an average pace at or faster than the slow edge of [anchor]'s M
     * band, or an average heart rate at or above [thresholdHrFloor]. Without an anchor or a floor that check is left out.
     */
    fun likelyEffort(
        run: RunActivity,
        hardEffortIds: Set<String>,
        anchor: AnchorCandidate?,
        thresholdHrFloor: Double?,
    ): Boolean {
        if (isEffort(run, hardEffortIds)) return true
        val name = run.name.orEmpty()
        if (WORKOUT_NAME.containsMatchIn(name)) return true
        if (EASY_NAME.containsMatchIn(name)) return false
        // A run without a distance or a time is judged by the one it has.
        val distance = run.distanceM ?: MIN_EFFORT_DISTANCE_M
        val time = run.movingTimeSec ?: MIN_EFFORT_TIME_SEC
        if (distance < MIN_EFFORT_DISTANCE_M || time < MIN_EFFORT_TIME_SEC) return false
        val pace = run.paceSecPerMi
        val marathonSlowest = anchor?.let { Vdot.zones(anchorVdot(it)).m.slowSecPerMi }
        if (pace != null && marathonSlowest != null && pace <= marathonSlowest) return true
        val heartRate = run.averageHeartrate
        return heartRate != null && thresholdHrFloor != null && heartRate >= thresholdHrFloor
    }

    // Name words that mark a run as a race or workout, case-insensitive whole words; "6 x" and "6x" count too: app default
    // (no book source).
    private val WORKOUT_NAME =
        Regex(
            """\b(race|parkrun|tt|time trial|attempt|tempo|threshold|intervals?|reps?|fartlek|hills?|track|sub-t|vo2\w*|progression)\b""" +
                """|\b\d+\s?x(?=\d|\b)""",
            RegexOption.IGNORE_CASE,
        )

    // Name words that mark a run as easy: app default (no book source).
    private val EASY_NAME = Regex("""\b(easy|recovery|long|shake-?out|walk)\b""", RegexOption.IGNORE_CASE)

    // A run under 1 mi or 10 min is no likely effort by its numbers: app default (no book source).
    private const val MIN_EFFORT_DISTANCE_M = METERS_PER_MILE
    private const val MIN_EFFORT_TIME_SEC = 600

    /** Weeks back from today in which [defaultAnchor] looks first. */
    const val RECENT_ANCHOR_WEEKS = 12

    /**
     * The best recent effort (user decision 2026-12-02): the candidate with the highest VDOT ([anchorVdot]) dated within
     * [RECENT_ANCHOR_WEEKS] weeks of [today], or, with none there, within [LOOKBACK_WEEKS]; on equal VDOT the newer one.
     * A newer effort run below race effort (a progressive 10K, say) thus never displaces a faster recent race. Null
     * without a candidate in the lookback window.
     */
    fun defaultAnchor(
        candidates: List<AnchorCandidate>,
        today: LocalDate,
    ): AnchorCandidate? {
        val inWindow = candidates.filter { !it.date.isBefore(today.minusWeeks(LOOKBACK_WEEKS.toLong())) && !it.date.isAfter(today) }
        val recent = inWindow.filter { !it.date.isBefore(today.minusWeeks(RECENT_ANCHOR_WEEKS.toLong())) }
        return recent.ifEmpty { inWindow }.maxWithOrNull(compareBy<AnchorCandidate>({ anchorVdot(it) }, { it.date }))
    }

    /**
     * The effort with embedded recoveries removed: a standing recovery inside an activity is not race time.
     * Recovery intervals carry only elapsed time, so they come off the activity's elapsed time (like from like);
     * taking them off moving time, which already excludes standing, would remove a standing recovery twice and
     * inflate VDOT. Null when the activity lacks a distance or elapsed time (redacted or manual entries) or when
     * nothing positive remains once recoveries are removed, so no candidate yields a non-finite VDOT.
     */
    fun stripRecoveries(activity: RunActivity): AnchorCandidate? {
        val distanceM = activity.distanceM ?: return null
        val elapsedSec = activity.elapsedTimeSec ?: return null
        val recoveries = activity.intervals.filter { it.type == RECOVERY_INTERVAL_TYPE }
        val effortDistanceM = distanceM - recoveries.sumOf { it.distanceM }
        val effortSec = elapsedSec.toDouble() - recoveries.sumOf { it.elapsedTimeSec }
        if (effortDistanceM <= 0.0 || effortSec <= 0.0) return null
        return AnchorCandidate(
            source = if (activity.race) AnchorSource.RACE else AnchorSource.HARD_EFFORT,
            date = activity.startDateLocal.toLocalDate(),
            distanceM = effortDistanceM,
            timeSec = effortSec,
            activityId = activity.id,
        )
    }

    /** The standard race distance within 5% of [distanceM], or null when none is (SPEC AC 151). */
    fun standardDistance(distanceM: Double): Double? = STANDARD_DISTANCES_M.firstOrNull { abs(distanceM - it) <= NORMALISE_TOLERANCE * it }

    /** Rescales an effort within 5% of a standard race distance to that distance (`t_norm = t_raw × standard / actual`). */
    fun normalise(c: AnchorCandidate): AnchorCandidate {
        val standard = standardDistance(c.distanceM) ?: return c
        return c.copy(distanceM = standard, timeSec = c.timeSec * standard / c.distanceM)
    }

    fun anchorVdot(c: AnchorCandidate): Double = normalise(c).let { Vdot.vdot(it.distanceM, it.timeSec) }
}
