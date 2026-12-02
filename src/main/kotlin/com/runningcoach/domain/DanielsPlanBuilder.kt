package com.runningcoach.domain

import java.time.DayOfWeek
import kotlin.math.min

/**
 * Daniels distance-based weeks, the structure of `R/scripts/build_feb_direct_plan.py` without its athlete numbers:
 * base, R, I and T phases in that order; volume ramping to the ceiling 3 weeks before race week, then descending;
 * one quality session a week sized to the per-session caps; strides on one easy run as the second stimulus.
 */
internal object DanielsPlanBuilder : MethodPlanBuilder {
    /** Training phase of a Daniels week, in plan order. */
    private enum class Phase { BASE, R, I, T }

    // Threshold work is race-specific, so when weeks are short I is cut before T (`R/AGENTS.md` §6 rule 4); three T
    // weeks also keep I out of the last 3 weeks before race week.
    private const val MIN_T_WEEKS = 3

    private const val RAMP_START_SHARE = 0.75
    private val TAPER_SHARES = listOf(0.88, 0.76)
    private const val RACE_WEEK_SHARE = 0.5
    private const val MAX_REPS = 8
    private const val STRIDE_REPS = 6
    private const val STRIDE_SEC = 20
    private const val WALK_BACK_SEC = 60
    private const val WARM_UP_M = METERS_PER_MILE
    private const val TENTH_MILE = METERS_PER_MILE / 10

    // Weeks from the peak week to race week inclusive: the taper weeks, then race week (AC 69: peak 3 weeks out).
    private val WEEKS_AFTER_PEAK = TAPER_SHARES.size + 1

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
            Phase.T to Session(Zone.T, StepLabels.T, listOf(Rep(METERS_PER_MILE, DistanceUnit.MI), km(1000.0)), jogSec = 60) { it.t },
        )

    override val roundingUnit = TENTH_MILE
    override val easyNote: String? = null

    /** The peak week at the ceiling; earlier weeks ramp up to it, never above it; later weeks strictly descend. */
    override fun trainingWeeks(plan: PlanContext): List<Week> {
        val ceiling = plan.spec.volumeCeiling
        val peak = plan.spec.weeks - 1 - WEEKS_AFTER_PEAK
        val peakWeek = plan.week(peak, ceiling)
        val ramp =
            (0 until peak).map { w ->
                plan.week(w, min(ceiling * (RAMP_START_SHARE + (1 - RAMP_START_SHARE) * w / peak), peakWeek.volume))
            }
        // Each taper week also stays a unit under the built week before it, which a capped week may fall short of.
        val taper =
            TAPER_SHARES
                .withIndex()
                .runningFold(
                    peakWeek,
                ) { previous, (i, share) -> plan.week(peak + 1 + i, min(ceiling * share, previous.volume - plan.unit)) }
                .drop(1)
        return ramp + peakWeek + taper
    }

    override fun sessions(
        plan: PlanContext,
        weekIndex: Int,
        count: Int,
        target: Double,
    ): List<List<StepNode>>? {
        val session = SESSIONS[phases(plan.spec.weeks - 1)[weekIndex]]
        if (count == 0 || session == null) return emptyList()
        val steps = quality(session, plan, target) ?: return null
        return List(count) { steps }
    }

    /** Strides on the easy run spaced furthest from the long run and the quality day. */
    override fun extra(plan: PlanContext): Pair<DayOfWeek, StepNode> {
        val schedule = plan.schedule
        val fixed = setOf(plan.spec.longRunDay) + schedule.qualityDays
        return pickSpaced(schedule.runDays - fixed, 1, fixed).single() to strides(plan.bands)
    }

    /** Half the last training week, and strictly below it with the race included (AC 69). */
    override fun raceWeekBudget(
        plan: PlanContext,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double = min(RACE_WEEK_SHARE * lastWeekVolume, lastWeekVolume - raceVolume - plan.unit)

    /** AC 69: the week 3 weeks before race week is at least every other week, and each later week strictly less. */
    override fun shapeHolds(weekVolumes: List<Double>): Boolean {
        val peak = weekVolumes.size - 1 - WEEKS_AFTER_PEAK
        return weekVolumes.all { it <= weekVolumes[peak] } &&
            (peak + 1 until weekVolumes.size).all { weekVolumes[it] < weekVolumes[it - 1] }
    }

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
        // Against the least the week can come to, so the cap holds on the built week.
        val zoneBudget = method.sessionZoneCaps.getValue(session.zone) * (target - plan.roundingLoss)
        val thresholdSec = method.thresholdMaxSecPerSession.toDouble()
        val (rep, count) =
            session.reps
                .map { rep ->
                    val byCap = minOf(MAX_REPS, floorUnits(zoneBudget, rep.distanceM))
                    // The band's slow end gives the longest a rep can take.
                    val repSec = rep.distanceM / METERS_PER_MILE * band.slowSecPerMi
                    rep to if (session.zone == method.thresholdZone) minOf(byCap, floorUnits(thresholdSec, repSec)) else byCap
                }.filter { it.second > 0 }
                .maxByOrNull { (rep, count) -> rep.distanceM * count } ?: return null
        val work = LeafStep(session.label, null, rep.distanceM, rep.unit, band, StepIntensity.INTERVAL)
        return listOf(
            LeafStep(StepLabels.WARM_UP, null, WARM_UP_M, DistanceUnit.MI, bands.e, StepIntensity.WARMUP),
            RepeatBlock(count, listOf(work, jog(session.jogSec, bands))),
            LeafStep(StepLabels.COOL_DOWN, null, WARM_UP_M, DistanceUnit.MI, bands.e, StepIntensity.COOLDOWN),
        )
    }

    override fun easy(
        units: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.EASY, null, units * TENTH_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE)

    private fun jog(
        seconds: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.JOG, seconds, null, null, bands.rest, StepIntensity.REST)

    private fun strides(bands: MethodBands) =
        RepeatBlock(
            STRIDE_REPS,
            listOf(
                LeafStep(StepLabels.STRIDES, STRIDE_SEC, null, null, checkNotNull(bands.r), StepIntensity.ACTIVE),
                LeafStep(StepLabels.WALK_BACK, WALK_BACK_SEC, null, null, bands.rest, StepIntensity.REST),
            ),
        )
}
