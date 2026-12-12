package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.math.abs

/**
 * Where a fitness anchor comes from: a race, a run marked as a hard effort, a result entered by hand, or, with none of
 * those, an estimate from the athlete's recent easy running ([EASY_RUNS], [AnchorSelector.easyRunEstimate]; QA-1).
 */
enum class AnchorSource { RACE, HARD_EFFORT, MANUAL, EASY_RUNS, PROJECTED }

/** How an anchor's source is shown, and names an anchor that has no activity name of its own. */
val AnchorSource.label: String
    get() =
        when (this) {
            AnchorSource.RACE -> "Race"
            AnchorSource.HARD_EFFORT -> "Hard effort"
            AnchorSource.MANUAL -> "Entered by hand"
            AnchorSource.EASY_RUNS -> "Estimated from your easy runs"
            AnchorSource.PROJECTED -> "Projected from planned training"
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
 * Picks the fitness anchor from races, user-marked hard efforts and manual results; easy-run pace is never one of those
 * candidates, and only stands in, as a marked estimate ([easyRunEstimate]), while there is none (QA-1).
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
        val oldest = today.minus(LOOKBACK_WEEKS, DateTimeUnit.WEEK)
        // A race-flagged ride or swim says nothing about running fitness.
        val fromActivities =
            activities
                .filter { it.type in RUN_TYPES && isEffort(it, hardEffortIds) }
                .mapNotNull(::stripRecoveries)
        val fromManual = manual.map { AnchorCandidate(AnchorSource.MANUAL, it.date, it.distanceM, it.timeSec, null) }
        return (fromActivities + fromManual)
            .filter { it.date >= oldest && it.date <= today }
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
     * ([WORKOUT_NAME_HINTS]); else, unless it is an easy-sounding name ([EASY_NAME]), an average pace at or faster than
     * the slow edge of [anchor]'s M band, or an average heart rate at or above [thresholdHrFloor]. Numeric effort evidence
     * overrides easy names and short runs. Without an anchor or a floor that check is left out.
     */
    fun likelyEffort(
        run: RunActivity,
        hardEffortIds: Set<String>,
        anchor: AnchorCandidate?,
        thresholdHrFloor: Double?,
    ): Boolean {
        if (isEffort(run, hardEffortIds)) return true
        val name = run.name.orEmpty()
        val easyName = EASY_NAME.containsMatchIn(name)
        if (!easyName && RACE_NAME.containsMatchIn(name)) return true
        if (WORKOUT_NAME_HINTS.any { it.containsMatchIn(name) }) return true
        val pace = run.paceSecPerMi
        val marathonSlowest = anchor?.let { Vdot.zones(anchorVdot(it)).m.slowSecPerMi }
        if (pace != null && marathonSlowest != null && pace <= marathonSlowest) return true
        val heartRate = run.averageHeartrate
        if (heartRate != null && thresholdHrFloor != null && heartRate >= thresholdHrFloor) return true
        // All other runs, including short or easy-named ones, need one of the positive cues above.
        return false
    }

    // Name hints that suggest a race or workout, case-insensitive whole words: app default (no book source).
    private val RACE_NAME = Regex("""\brace\b""", RegexOption.IGNORE_CASE)
    private val WORKOUT_NAME_HINTS =
        listOf(
            Regex(
                """\b(parkrun|tt|time trial|attempt|tempo|threshold|intervals?|reps?|fartlek|track|sub-t|vo2\w*|progression)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""\b\d+\s?x(?=\d|\b)""", RegexOption.IGNORE_CASE),
            Regex("""\bhill\s+(repeats?|sprints?|workout)\b""", RegexOption.IGNORE_CASE),
            Regex("""\b\d+\s?x\b.*\bhills?\b""", RegexOption.IGNORE_CASE),
            Regex("""^hills$""", RegexOption.IGNORE_CASE),
        )

    // Name words that mark a run as easy: app default (no book source).
    private val EASY_NAME = Regex("""\b(easy|recovery|long\s+run|shake-?out|walk)\b""", RegexOption.IGNORE_CASE)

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
        val inWindow = candidates.filter { it.date >= today.minus(LOOKBACK_WEEKS, DateTimeUnit.WEEK) && it.date <= today }
        val recent = inWindow.filter { it.date >= today.minus(RECENT_ANCHOR_WEEKS, DateTimeUnit.WEEK) }
        return recent.ifEmpty { inWindow }.maxWithOrNull(compareBy<AnchorCandidate>({ anchorVdot(it) }, { it.date }))
    }

    /**
     * The effort with embedded recoveries removed: a standing recovery inside an activity is not race time.
     * Recovery intervals carry only elapsed time, so they come off the activity's elapsed time (like from like);
     * taking them off moving time, which already excludes standing, would remove a standing recovery twice and
     * inflate VDOT. Intervals that are all recoveries mark no rest inside the effort: intervals.icu types intervals by
     * intensity against the athlete's threshold setting, so a steady effort slower than that setting can come back as
     * nothing but recoveries, and the whole activity is then the effort. Null when the activity lacks a distance or
     * elapsed time (redacted or manual entries) or when nothing positive remains once recoveries are removed, so no
     * candidate yields a non-finite VDOT.
     */
    fun stripRecoveries(activity: RunActivity): AnchorCandidate? {
        val distanceM = activity.distanceM ?: return null
        val elapsedSec = activity.elapsedTimeSec ?: return null
        val recoveries =
            activity.intervals
                .filter { it.type == RECOVERY_INTERVAL_TYPE }
                .takeIf { it.size < activity.intervals.size }
                .orEmpty()
        val effortDistanceM = distanceM - recoveries.sumOf { it.distanceM }
        val effortSec = elapsedSec.toDouble() - recoveries.sumOf { it.elapsedTimeSec }
        if (effortDistanceM <= 0.0 || effortSec <= 0.0) return null
        return AnchorCandidate(
            source = if (activity.race) AnchorSource.RACE else AnchorSource.HARD_EFFORT,
            date = activity.startDateLocal.date,
            distanceM = effortDistanceM,
            timeSec = effortSec,
            activityId = activity.id,
        )
    }

    /** Weeks back, from today, whose easy runs set the typical easy pace ([typicalEasyPace]). */
    const val EASY_PACE_WEEKS = 8L

    // App defaults (no book source): the fewest easy runs a typical pace is read from, and the shortest run that counts.
    private const val EASY_PACE_MIN_RUNS = 3
    private const val EASY_RUN_MIN_SEC = 600

    // App default (no book source): how near the athlete's typical easy pace a ticked effort's moving pace marks it as an
    // easy run (QA-1, batch A COR-2): 30 s/mi, about 19 s/km.
    private const val EASY_LOOKALIKE_SEC_PER_MI = 30.0

    /** The warning beside an anchor that [looksEasy] (QA-1). */
    const val LOOKS_EASY_WARNING = "This run looks like an easy run; paces from it may be too slow."

    /**
     * The athlete's typical recent easy pace in sec/mi: the median moving pace of the runs of the last [EASY_PACE_WEEKS]
     * weeks before [today] that are not likely efforts (races, marked hard efforts, workout names, or an average heart
     * rate at or above [thresholdHrFloor]; [likelyEffort] with no anchor, batch A COR-3), each at least a mile and 10
     * minutes long; null with fewer than 3 of them.
     */
    fun typicalEasyPace(
        runs: List<RunActivity>,
        hardEffortIds: Set<String>,
        today: LocalDate,
        thresholdHrFloor: Double? = null,
    ): Double? {
        val from = today.minus(EASY_PACE_WEEKS.toInt(), DateTimeUnit.WEEK)
        val paces =
            runs
                .filter {
                    it.type in RUN_TYPES &&
                        it.startDateLocal.date.let { d -> d >= from && d < today }
                }.filter { !likelyEffort(it, hardEffortIds, null, thresholdHrFloor) }
                .filter { (it.distanceM ?: 0.0) >= METERS_PER_MILE && (it.movingTimeSec ?: 0) >= EASY_RUN_MIN_SEC }
                .mapNotNull { it.paceSecPerMi }
                .sorted()
        if (paces.size < EASY_PACE_MIN_RUNS) return null
        val mid = paces.size / 2
        return if (paces.size % 2 == 1) paces[mid] else (paces[mid - 1] + paces[mid]) / 2
    }

    /**
     * The anchor estimated from the athlete's easy running when no race, hard effort or result is there (QA-1): the
     * VDOT whose easy band holds their [typicalEasyPace], taken on the conservative side, the lowest such VDOT, whose
     * band's fast edge is that pace (Daniels DRF ch. 4 puts E running at about 59 to 74% of VO2max, ch. 5 sets the band
     * by VDOT; ch. 2 and ch. 11 set paces by races, else by a conservative estimate). Expressed as the 5K that VDOT
     * predicts, dated [today], so every VDOT reading of an anchor reads it alike; null without a typical easy pace. Runs
     * at or above [thresholdHrFloor] are left out of the easy runs.
     */
    fun easyRunEstimate(
        runs: List<RunActivity>,
        hardEffortIds: Set<String>,
        today: LocalDate,
        thresholdHrFloor: Double? = null,
    ): AnchorCandidate? {
        val pace = typicalEasyPace(runs, hardEffortIds, today, thresholdHrFloor) ?: return null
        val vdot = Vdot.fromPace(pace, ZonePoint.E_FAST)
        val time = Vdot.raceTimeSecOrNull(vdot, FIVE_K_M) ?: return null
        return AnchorCandidate(AnchorSource.EASY_RUNS, today, FIVE_K_M, time, null)
    }

    /**
     * Whether [candidate], a run the athlete ticked as a hard effort, looks like an easy run (QA-1): its moving pace is
     * within [EASY_LOOKALIKE_SEC_PER_MI] of the athlete's moving [easyPace], or slower, so paces set from it would be
     * slower than their own easy running. Never a race (race-flagged or entered by hand): a novice's race can be run near
     * their easy pace (batch A COR-2). The effort's moving pace is [run]'s when the candidate is the whole activity, like
     * the easy pace's, else the candidate's own once recoveries are taken off.
     */
    fun looksEasy(
        candidate: AnchorCandidate,
        easyPace: Double?,
        run: RunActivity? = null,
    ): Boolean {
        if (easyPace == null || candidate.activityId == null || candidate.source != AnchorSource.HARD_EFFORT) return false
        val whole = run?.takeIf { it.id == candidate.activityId && it.distanceM == candidate.distanceM }
        val effortPace = whole?.paceSecPerMi ?: (candidate.timeSec / (candidate.distanceM / METERS_PER_MILE))
        return effortPace >= easyPace - EASY_LOOKALIKE_SEC_PER_MI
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
