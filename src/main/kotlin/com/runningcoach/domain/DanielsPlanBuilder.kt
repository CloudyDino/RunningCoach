package com.runningcoach.domain

import java.time.DayOfWeek
import kotlin.math.min

/**
 * Daniels distance-based weeks, the structure of `R/scripts/build_feb_direct_plan.py` without its athlete numbers:
 * base, R, I and T phases in that order; volume ramping to the ceiling 3 weeks before race week, then descending;
 * one quality session a week sized to the per-session caps; strides on one easy run as the second stimulus.
 */
internal object DanielsPlanBuilder : MethodPlanBuilder {
    private const val PHASE_COUNT = 4

    // Threshold work is race-specific, so when weeks are short I is cut before T (`R/AGENTS.md` §6 rule 4); three T
    // weeks also keep I out of the last 3 weeks before race week.
    private const val MIN_T_WEEKS = 3

    private const val LONG_RUN_SHARE = 0.30
    private const val RAMP_START_SHARE = 0.75
    private val TAPER_SHARES = listOf(0.88, 0.76)
    private const val RACE_WEEK_SHARE = 0.5
    private const val MAX_REPS = 8
    private const val STRIDE_REPS = 6
    private const val STRIDE_SEC = 20
    private const val WALK_BACK_SEC = 60
    private const val WARM_UP_M = METERS_PER_MILE
    private const val TENTH_MILE = METERS_PER_MILE / 10

    // A week's floored easy runs fall short of its target by under one tenth of a mile; two leave float headroom.
    private const val ROUNDING_LOSS = 2 * TENTH_MILE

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

    override fun build(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): List<PlannedWorkout> {
        val trainingWeeks = spec.weeks - 1
        val phases = phases(trainingWeeks)
        val peak = trainingWeeks - TAPER_SHARES.size - 1
        val nonQualityDays = schedule.runDays - spec.longRunDay - schedule.qualityDays
        val stridesDay = pickSpaced(nonQualityDays, 1, setOf(spec.longRunDay) + schedule.qualityDays).single()
        val week = { w: Int, target: Double -> week(spec, bands, schedule, w, phases[w], target, stridesDay) }
        val peakWeek = week(peak, spec.volumeCeiling)
        val peakVolume = peakWeek.sumOf { it.volume }
        val weeks =
            (0 until trainingWeeks).map { w ->
                when {
                    w == peak -> peakWeek
                    // Capped by the built peak so rounding never lifts a ramp week above it.
                    w < peak -> week(w, min(spec.volumeCeiling * (RAMP_START_SHARE + (1 - RAMP_START_SHARE) * w / peak), peakVolume))
                    else -> week(w, spec.volumeCeiling * TAPER_SHARES[w - peak - 1])
                }
            }
        val race = raceWorkout(spec, bands)
        val lastWeekVolume = weeks.last().sumOf { it.volume }
        // Strictly below the last training week, race included (AC 69).
        val budget = min(RACE_WEEK_SHARE * lastWeekVolume, lastWeekVolume - race.volume - TENTH_MILE)
        val easyTenths = raceWeekEasyUnits(budget, TENTH_MILE, schedule.raceWeekEasyDays.size, weeks.last(), VolumeUnit.DISTANCE_M)
        val raceWeekEasy =
            schedule.raceWeekEasyDays.zip(easyTenths) { day, units ->
                plannedWorkout(spec, dateIn(spec, trainingWeeks, day), WorkoutKind.EASY, Phase.RACE, listOf(easy(units, bands)))
            }
        return weeks.flatten() + raceWeekEasy + race
    }

    /**
     * Each week's easy runs must keep the method minimum even in the lowest week, with every quality session at
     * its largest; race week needs room for its easy runs at the minimum and must stay below the last training week.
     */
    override fun minimumCeiling(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): Double {
        val easyFloor = spec.method.easyRunMinimum + TENTH_MILE
        val jogs = MAX_REPS * SESSIONS.values.maxOf { jog(it.jogSec, bands).volume(VolumeUnit.DISTANCE_M) }
        val strides = volumeOf(listOf(strides(bands)), VolumeUnit.DISTANCE_M)
        val largestCap = spec.method.sessionZoneCaps.maxOf { it.value }
        val freeShare = 1 - LONG_RUN_SHARE - largestCap
        val easyRuns = schedule.runDays.size - 1 - schedule.qualityDays.size
        val training = (easyRuns * easyFloor + 2 * WARM_UP_M + jogs + strides) / (freeShare * min(RAMP_START_SHARE, TAPER_SHARES.min()))
        val raceWeekRuns = schedule.raceWeekEasyDays.size
        val race = raceWorkout(spec, bands).volume
        val taper = (raceWeekRuns * easyFloor / RACE_WEEK_SHARE + ROUNDING_LOSS) / TAPER_SHARES.last()
        val belowLastWeek = (race + raceWeekRuns * easyFloor + TENTH_MILE + ROUNDING_LOSS) / TAPER_SHARES.last()
        return maxOf(training, taper, belowLastWeek)
    }

    /** Base, R, I and T weeks: T takes what quarters leave (at least [MIN_T_WEEKS]), then I, R and base shrink to fit. */
    private fun phases(trainingWeeks: Int): List<Phase> {
        val quarter = trainingWeeks / PHASE_COUNT
        val t = maxOf(MIN_T_WEEKS, trainingWeeks - (PHASE_COUNT - 1) * quarter)
        val i = min(quarter, trainingWeeks - t)
        val r = min(quarter, trainingWeeks - t - i)
        val base = trainingWeeks - t - i - r
        return List(base) { Phase.BASE } + List(r) { Phase.R } + List(i) { Phase.I } + List(t) { Phase.T }
    }

    /** A training week of about [target] metres: 30% long run, the phase's quality session, easy runs share the rest. */
    private fun week(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
        weekIndex: Int,
        phase: Phase,
        target: Double,
        stridesDay: DayOfWeek,
    ): List<PlannedWorkout> {
        fun workout(
            day: DayOfWeek,
            kind: WorkoutKind,
            steps: List<StepNode>,
        ) = plannedWorkout(spec, dateIn(spec, weekIndex, day), kind, phase, steps)

        val long = listOf(easy(floorUnits(LONG_RUN_SHARE * target, TENTH_MILE), bands).copy(label = StepLabels.LONG))
        val session = SESSIONS[phase]?.let { quality(it, spec.method, bands, target) }
        val qualityDays = if (session == null) emptyList() else schedule.qualityDays
        val easyDays = schedule.runDays - spec.longRunDay - qualityDays
        val strides = strides(bands)
        val fixed = listOfNotNull(long, session, listOf(strides)).sumOf { volumeOf(it, VolumeUnit.DISTANCE_M) }
        val easyUnits = distribute(floorUnits(target - fixed, TENTH_MILE), easyDays.size)
        return listOf(workout(spec.longRunDay, WorkoutKind.LONG, long)) +
            session?.let { steps -> qualityDays.map { workout(it, WorkoutKind.QUALITY, steps) } }.orEmpty() +
            easyDays.zip(easyUnits) { day, units ->
                workout(day, WorkoutKind.EASY, listOf(easy(units, bands)) + if (day == stridesDay) listOf(strides) else emptyList())
            }
    }

    /**
     * Warm-up, reps and cool-down. The rep option covering the most distance wins, with reps limited so the
     * session's zone distance stays within its cap of the week (AC 62-64) and threshold time within the ceiling (AC 65).
     */
    private fun quality(
        session: Session,
        method: TrainingMethod,
        bands: MethodBands,
        target: Double,
    ): List<StepNode> {
        val band = checkNotNull(session.band(bands)) { "Daniels bands lack ${session.zone}" }
        // Against the least the week can come to, so the cap holds on the built week.
        val zoneBudget = method.sessionZoneCaps.getValue(session.zone) * (target - ROUNDING_LOSS)
        val thresholdSec = method.thresholdMaxSecPerSession.toDouble()
        val (rep, count) =
            session.reps
                .map { rep ->
                    val byCap = minOf(MAX_REPS, floorUnits(zoneBudget, rep.distanceM))
                    // The band's slow end gives the longest a rep can take.
                    val repSec = rep.distanceM / METERS_PER_MILE * band.slowSecPerMi
                    rep to if (session.zone == method.thresholdZone) minOf(byCap, floorUnits(thresholdSec, repSec)) else byCap
                }.filter { it.second > 0 }
                .maxBy { (rep, count) -> rep.distanceM * count }
        val work = LeafStep(session.label, null, rep.distanceM, rep.unit, band, StepIntensity.INTERVAL)
        return listOf(
            LeafStep(StepLabels.WARM_UP, null, WARM_UP_M, DistanceUnit.MI, bands.e, StepIntensity.WARMUP),
            RepeatBlock(count, listOf(work, jog(session.jogSec, bands))),
            LeafStep(StepLabels.COOL_DOWN, null, WARM_UP_M, DistanceUnit.MI, bands.e, StepIntensity.COOLDOWN),
        )
    }

    private fun easy(
        tenths: Int,
        bands: MethodBands,
    ) = LeafStep(StepLabels.EASY, null, tenths * TENTH_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE)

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
