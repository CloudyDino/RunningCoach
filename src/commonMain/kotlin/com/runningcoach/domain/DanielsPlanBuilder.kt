package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlin.math.min

/**
 * Daniels distance-based weeks, the structure of `R/scripts/build_feb_direct_plan.py` without its athlete numbers:
 * base, R, I and T phases in that order; volume rising along the progression rule to a peak before the race distance's
 * taper, then descending; one quality session a week sized to the per-session caps; strides on one easy run as the
 * second stimulus. A Base plan adds hill sprints and keeps its T sessions to its later weeks; a Maintenance plan
 * alternates T and R weeks (Daniels' Running Formula ch. 13).
 */
internal object DanielsPlanBuilder : MethodPlanBuilder {
    /** Training phase of a Daniels week, in plan order. */
    private enum class Phase { BASE, R, I, T }

    // Threshold work is race-specific, so when weeks are short I is cut before T (`R/AGENTS.md` §6 rule 4); three T
    // weeks also keep I out of the last 3 weeks before race week.
    private const val MIN_T_WEEKS = 3

    private const val MAX_REPS = 8
    private const val STRIDE_REPS = 6
    private const val STRIDE_SEC = 20
    private const val WALK_BACK_SEC = 60
    private const val HILL_SPRINT_SEC = 10
    private const val HILL_WALK_BACK_SEC = 90

    // A Base plan's strides start in full week 2 (SPEC AC 114).
    private const val FIRST_BASE_STRIDES_WEEK = 2

    // A Base plan's hill sprints (SPEC AC 115): from full week 3, on a week of at least two easy runs besides the long
    // run, 2 reps the first hill week and one more each later one, at most 6.
    private const val FIRST_HILL_WEEK = 3
    private const val MIN_HILL_EASY_RUNS = 2
    private const val FIRST_HILL_REPS = 2
    private const val MAX_HILL_REPS = 6

    // The warm-up, the cool-down and the longer threshold rep are a mile, or 1.6 km in a plan written in kilometres (QA-6).
    private val MILE = mapOf(DistanceUnit.MI to Rep(METERS_PER_MILE, DistanceUnit.MI), DistanceUnit.KM to km(1600.0))

    private class Rep(
        val distanceM: Double,
        val unit: DistanceUnit,
    )

    /** A phase's quality session: rep options longest first, the jog between reps, and the zone's band. */
    private class Session(
        val zone: Zone,
        val label: String,
        val reps: List<Rep>,
        val jogSec: Int,
        val band: (MethodBands) -> PaceBand?,
    )

    private fun km(distanceM: Double) = Rep(distanceM, DistanceUnit.KM)

    // Rep options longest first: reps get longer, not more numerous, when the cap is tight (`R/AGENTS.md` §6 rule 3).
    private val SESSIONS =
        mapOf(
            Phase.R to Session(Zone.R, StepLabels.R, listOf(km(400.0), km(200.0)), jogSec = 120) { it.r },
            Phase.I to Session(Zone.I, StepLabels.I, listOf(km(1000.0), km(800.0)), jogSec = 180) { it.i },
            Phase.T to Session(Zone.T, StepLabels.T, listOf(MILE.getValue(DistanceUnit.MI), km(1000.0)), jogSec = 60) { it.t },
        )

    override val easyNote: String? = null

    override fun sessions(
        plan: PlanContext,
        fullWeek: Int,
        count: Int,
        target: Double,
    ): List<List<StepNode>>? {
        val session =
            when (plan.spec.goal.type) {
                // Race week keeps a T session (Daniels' Running Formula ch. 13's race weeks), the last phase's.
                PlanType.RACE -> SESSIONS[phases(plan.spec.fullWeeks - 1).getOrNull(fullWeek - 1) ?: Phase.T]
                PlanType.BASE -> SESSIONS[Phase.T]?.takeIf { plan.baseQualityWeek(fullWeek) }
                // T in weeks 1 and 3 of each 4-week block, R in weeks 2 and 4 (SPEC AC 120).
                PlanType.MAINTENANCE -> SESSIONS[if (fullWeek % 2 == 1) Phase.T else Phase.R]
                // A recovery plan holds no session (SPEC AC 126).
                PlanType.POST_RACE -> null
            }
        if (session == null) return emptyList()
        val steps = quality(session, plan, target) ?: return null
        return List(count) { steps }
    }

    /**
     * A Starter week's T session short of Daniels' minimum of T work ([DanielsBands]) run easy instead, at the session's
     * own volume: the week keeps its shape, long run and volume, with no T work in it.
     */
    override fun asEasy(
        plan: PlanContext,
        fullWeek: Int,
        steps: List<StepNode>,
    ): List<StepNode>? {
        val t = steps.filterIsInstance<RepeatBlock>().any { block -> block.steps.any { it.label == StepLabels.T } }
        if (!t || !plan.starterWeek(fullWeek) || workOf(steps) >= DanielsBands.MIN_T_WORK_M - VolumeMath.VOLUME_EPSILON) return null
        val volume = volumeOf(steps, VolumeUnit.DISTANCE_M)
        return listOf(LeafStep(StepLabels.EASY, null, volume, plan.spec.distanceUnit, plan.bands.e, StepIntensity.ACTIVE))
    }

    /** The distance a session's reps cover, warm-up, jogs and cool-down left out. */
    private fun workOf(steps: List<StepNode>): Double =
        steps.filterIsInstance<RepeatBlock>().sumOf { block ->
            block.reps * block.steps.filter { it.intensity == StepIntensity.INTERVAL }.sumOf { it.distanceM ?: 0.0 }
        }

    /** Strides on the easy run spaced furthest from the long run and the quality day; a Base plan's from full week 2. */
    override fun extra(
        plan: PlanContext,
        fullWeek: Int?,
    ): Pair<DayOfWeek, StepNode>? {
        val firstWeek =
            when (plan.spec.goal.type) {
                PlanType.BASE -> FIRST_BASE_STRIDES_WEEK
                PlanType.RACE, PlanType.MAINTENANCE, PlanType.POST_RACE -> null
            }
        if (firstWeek != null && (fullWeek ?: 0) < firstWeek) return null
        val schedule = plan.schedule
        val fixed = setOf(plan.spec.longRunDay) + schedule.qualityDays
        return pickSpaced(schedule.runDays - fixed, 1, fixed).single() to strides(plan.bands)
    }

    /** Strictly below the last training week, race week judged by its training, the race left out ([shapeVolume]). */
    override fun raceWeekBound(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double = lastWeekVolume - plan.unit

    /**
     * SPEC AC 53: the [peak] week, the one before the taper weeks, is at least every other week, and each later week
     * strictly less. An [exempt] week is neither compared nor compared against (AC 182).
     */
    override fun shapeHolds(
        weekVolumes: List<Double>,
        peak: Int,
        exempt: Set<Int>,
    ): Boolean = peakShapeBreaks(weekVolumes, peak, exempt, epsilon = 0.0).holds

    /** Base, R, I and T weeks: T takes what quarters leave (at least [MIN_T_WEEKS]), then I, R and base shrink to fit. */
    private fun phases(trainingWeeks: Int): List<Phase> {
        val quarter = trainingWeeks / Phase.entries.size
        val t = maxOf(MIN_T_WEEKS, trainingWeeks - (Phase.entries.size - 1) * quarter)
        val i = min(quarter, trainingWeeks - t)
        val r = min(quarter, trainingWeeks - t - i)
        val base = trainingWeeks - t - i - r
        return List(base) { Phase.BASE } + List(r) { Phase.R } + List(i) { Phase.I } + List(t) { Phase.T }
    }

    /**
     * Warm-up, reps and cool-down. The rep option covering the most distance wins, with reps limited so the
     * session's zone distance stays within its cap of the week (AC 62-64) and threshold time within the ceiling
     * (AC 65); null when no rep fits.
     */
    private fun quality(
        session: Session,
        plan: PlanContext,
        target: Double,
    ): List<StepNode>? {
        val method = plan.spec.method
        val bands = plan.bands
        val band = checkNotNull(session.band(bands)) { "Daniels bands lack ${session.zone}" }
        val mile = MILE.getValue(plan.spec.distanceUnit)
        // Against the least the week can come to, so the cap holds on the built week.
        val zoneBudget = method.sessionZoneCaps.getValue(session.zone) * (target - plan.roundingLoss)
        val thresholdSec = method.thresholdMaxSecPerSession.toDouble()
        val (rep, count) =
            session.reps
                // A mile rep is run as 1.6 km in a plan written in kilometres.
                .map { rep -> if (rep.unit == DistanceUnit.MI) mile else rep }
                .map { rep ->
                    val byCap = minOf(MAX_REPS, VolumeMath.floorUnits(zoneBudget, rep.distanceM))
                    // The band's slow end gives the longest a rep can take.
                    val repSec = rep.distanceM / METERS_PER_MILE * band.slowSecPerMi
                    rep to if (session.zone == method.thresholdZone) minOf(byCap, VolumeMath.floorUnits(thresholdSec, repSec)) else byCap
                }.filter { it.second > 0 }
                .maxByOrNull { (rep, count) -> rep.distanceM * count } ?: return null
        val work = LeafStep(session.label, null, rep.distanceM, rep.unit, band, StepIntensity.INTERVAL)
        return listOf(
            LeafStep(StepLabels.WARM_UP, null, mile.distanceM, mile.unit, bands.e, StepIntensity.WARMUP),
            RepeatBlock(count, listOf(work, jog(session.jogSec, bands))),
            LeafStep(StepLabels.COOL_DOWN, null, mile.distanceM, mile.unit, bands.e, StepIntensity.COOLDOWN),
        )
    }

    /** [units] tenths of the plan's unit, in that unit (QA-6). */
    override fun easy(
        units: Int,
        plan: PlanContext,
    ) = LeafStep(StepLabels.EASY, null, units * plan.unit, plan.spec.distanceUnit, plan.bands.e, StepIntensity.ACTIVE)

    private fun jog(
        seconds: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.JOG, seconds, null, null, bands.rest, StepIntensity.REST)

    /**
     * 10 s hill sprints at the R band, each with a 90 s walk back down (SPEC AC 115), from full week [FIRST_HILL_WEEK] on a
     * week of at least [MIN_HILL_EASY_RUNS] easy runs besides the long run: [FIRST_HILL_REPS] reps the first hill week
     * and one more each later one, at most [MAX_HILL_REPS].
     */
    override fun hillSprints(
        fullWeek: Int,
        hillWeek: Int,
        easyRuns: Int,
        bands: MethodBands,
    ): StepNode? {
        if (fullWeek < FIRST_HILL_WEEK || easyRuns < MIN_HILL_EASY_RUNS) return null
        return RepeatBlock(
            minOf(FIRST_HILL_REPS + hillWeek, MAX_HILL_REPS),
            listOf(
                LeafStep(StepLabels.HILL_SPRINTS, HILL_SPRINT_SEC, null, null, checkNotNull(bands.r), StepIntensity.ACTIVE),
                LeafStep(StepLabels.WALK_BACK, HILL_WALK_BACK_SEC, null, null, bands.rest, StepIntensity.REST),
            ),
        )
    }

    override fun strides(bands: MethodBands) =
        RepeatBlock(
            STRIDE_REPS,
            listOf(
                LeafStep(StepLabels.STRIDES, STRIDE_SEC, null, null, checkNotNull(bands.r), StepIntensity.ACTIVE),
                LeafStep(StepLabels.WALK_BACK, WALK_BACK_SEC, null, null, bands.rest, StepIntensity.REST),
            ),
        )
}

/** Where weekly volumes break Daniels' peak-then-fall shape: the weeks [above] the peak and those after it that do not fall ([flat]). */
internal class PeakShapeBreaks(
    val above: List<Int>,
    val flat: List<Int>,
) {
    val holds: Boolean get() = above.isEmpty() && flat.isEmpty()
}

/**
 * A week's volume of [volume] as the peak-then-fall shape judges it, the generator's check and rule 5 alike: less the
 * [races] it leaves out, each a race's volume and whether it is the plan's goal race. The goal race is always left out,
 * so race week is judged by its training, as Faster Road Racing Table 6.1 and Advanced Marathoning ch. 6 cut training
 * volume; another race only when it is longer than the athlete's [currentVolume] week
 * ([ProgressionRule.raceLeftOutOfVolume]).
 */
internal fun shapeVolume(
    volume: Double,
    races: List<Pair<Double, Boolean>>,
    currentVolume: Double?,
): Double = volume - races.filter { (race, goal) -> goal || ProgressionRule.raceLeftOutOfVolume(race, currentVolume) }.sumOf { it.first }

/**
 * Daniels' peak-then-fall shape (Daniels' Running Formula ch. 13; SPEC AC 53, 57, 181, 182) over [volumes]: the weeks
 * above the [peak] week by more than [epsilon], and the weeks after it not below the week before by more than
 * [epsilon]; a week merely equal to the peak is fine. An [exempt] week is neither compared nor compared against, so
 * with an exempt peak no week is above it. Shared by the generator's own check and rule 5.
 */
internal fun peakShapeBreaks(
    volumes: List<Double>,
    peak: Int,
    exempt: Set<Int>,
    epsilon: Double,
): PeakShapeBreaks =
    PeakShapeBreaks(
        above = if (peak in exempt) emptyList() else volumes.indices.filter { it !in exempt && volumes[it] > volumes[peak] + epsilon },
        flat =
            (peak + 1 until volumes.size).filter {
                it !in exempt && it - 1 !in exempt && volumes[it] >= volumes[it - 1] - epsilon
            },
    )
