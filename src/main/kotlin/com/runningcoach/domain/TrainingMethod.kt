package com.runningcoach.domain

import kotlin.math.roundToInt

enum class MethodId { DANIELS, SINGLES }

/** Unit a method budgets weekly volume in: metres for Daniels, seconds for Singles. */
enum class VolumeUnit { DISTANCE_M, TIME_SEC }

/**
 * The step's volume in [unit]: its own distance or duration when it has one, else the other converted at its band's
 * midpoint; 0.0 with nothing to convert. Generator and classifier measure weeks with this one estimate. Distance volume
 * is running distance, so a walk ([isWalk]: strides' and hill sprints' walk backs, a Singles session's walks) counts
 * none (QA-24); time volume is time on feet and counts it. With [walksCounted] a walk's distance counts as any other
 * step's: the measure of a plan written before QA-24, and of an external plan ([AnalysedPlan.walksCounted]).
 */
fun LeafStep.volume(
    unit: VolumeUnit,
    walksCounted: Boolean = false,
): Double {
    if (unit == VolumeUnit.DISTANCE_M && isWalk && !walksCounted) return 0.0
    val pace = pace?.midSecPerMi
    val distance = distanceM
    val duration = durationSec
    return when (unit) {
        VolumeUnit.DISTANCE_M ->
            distance ?: if (duration != null && pace != null) duration / pace * METERS_PER_MILE else 0.0
        VolumeUnit.TIME_SEC ->
            duration?.toDouble() ?: if (distance != null && pace != null) distance / METERS_PER_MILE * pace else 0.0
    }
}

/** Whether this step is a walk, by its label: a walk back or a walk, which is no running distance (QA-24). */
val LeafStep.isWalk: Boolean get() = label?.trim()?.lowercase()?.let { it == StepLabels.WALK_BACK || it == StepLabels.WALK } == true

/**
 * The pace bands a method derives from one VDOT; a band the method never prescribes is null. Generator, rules
 * engine and verifier all read bands from here so a plan's paces have one source.
 */
data class MethodBands(
    val e: PaceBand,
    val m: PaceBand?,
    val t: PaceBand?,
    val i: PaceBand?,
    val r: PaceBand?,
    val subT3: PaceBand?,
    val subT6: PaceBand?,
    val subT10: PaceBand?,
    val rest: PaceBand,
) {
    /** Every band this method prescribes. */
    fun all(): Set<PaceBand> = setOfNotNull(e, m, t, i, r, subT3, subT6, subT10, rest)

    /**
     * Each prescribed training band with its zone, in order E, M, T, I, R, then the 3, 6 and 10 minute sub-T bands, so
     * SUB_T appears once per sub-T band; the recovery band is left out.
     */
    fun byZone(): List<Pair<Zone, PaceBand>> =
        listOf(
            Zone.E to e,
            Zone.M to m,
            Zone.T to t,
            Zone.I to i,
            Zone.R to r,
            Zone.SUB_T to subT3,
            Zone.SUB_T to subT6,
            Zone.SUB_T to subT10,
        ).mapNotNull { (zone, band) -> band?.let { zone to it } }
}

/**
 * One training method's caps and bands: the single definition the generator, rules engine and verifier read, so a
 * cap is never restated elsewhere (`R/scripts/verify_feb_singles_plan.py` imports, never copies).
 */
interface TrainingMethod {
    val id: MethodId
    val volumeUnit: VolumeUnit
    val titleStyle: TitleStyle

    /** The book this method's rules come from. */
    val citation: String

    /** Largest long-run share of its week's volume. */
    val longRunMaxShare: Double

    /** Non-consecutive weeks allowed above [longRunMaxShare]. */
    val longRunExceptionAllowance: Int

    /** Whether a week of [runs] runs is held to [longRunMaxShare]: fewer runs cannot all stay under it. */
    fun longRunShareBinds(runs: Int): Boolean = runs * longRunMaxShare >= 1.0

    /**
     * Whether a run of [run] keeps the long-run share of its week, [weekRuns] being every workout's volume in that week,
     * the run's own included, [cappedRuns] of them held to a limited day's or a return window's cap: at most
     * [longRunMaxShare] of the week, or, in a week of too few uncapped runs to be held to the share ([longRunShareBinds]),
     * no longer than another of its runs, as the generator splits a week of too few runs evenly. A capped run counts as
     * a run fewer, so a 3-run week with one capped run is judged as a 2-run week (not an exception). The generator and
     * the classifier (rule 2, the verifier's long-run check) both judge the share by it.
     */
    fun longRunPassesShare(
        run: Double,
        weekRuns: List<Double>,
        cappedRuns: Int = 0,
    ): Boolean =
        run <= longRunMaxShare * weekRuns.sum() + VolumeMath.VOLUME_EPSILON ||
            (!longRunShareBinds(weekRuns.size - cappedRuns) && weekRuns.count { it >= run - VolumeMath.VOLUME_EPSILON } > 1)

    /** Per-session zone volume cap as a share of the week's volume, by zone. */
    val sessionZoneCaps: Map<Zone, Double>

    /** The zone whose time per session [thresholdMaxSecPerSession] caps. */
    val thresholdZone: Zone
    val thresholdMaxSecPerSession: Int

    fun maxQualitySessionsPerWeek(runsPerWeek: Int): Int

    /** How much an injury shortens the long run, in [volumeUnit]. */
    val injuryLongRunCut: Double

    /** Shortest easy run, in [volumeUnit]. */
    val easyRunMinimum: Double

    /** A long run fewer days than this before the race becomes a shakeout, unless race week keeps it ([HardDays.longRunWindow]). */
    val longRunMinDaysBeforeRace: Long

    /** A quality session fewer days than this before the race becomes a shakeout. */
    val qualityMinDaysBeforeRace: Long

    /** The down-week interval N the plan builder offers first (SPEC AC 84); the domain default is Off (AC 87). */
    val defaultDownWeekEvery: Int

    /**
     * The taper of a race plan to a [raceDistanceM] race tapering from a peak week of [weeklyVolume], in [volumeUnit]
     * (docs/DOMAIN.md "Taper by race distance").
     */
    fun taperShape(
        raceDistanceM: Double,
        weeklyVolume: Double,
    ): TaperShape

    /** What race week runs before a [raceDistanceM] race ([TaperShape.raceWeek]), whatever the load the taper weeks follow. */
    fun raceWeek(raceDistanceM: Double): RaceWeekShape

    /**
     * Whether [taperShape] for a [raceDistanceM] race follows the weekly volume, so a plan sizes it from the peak it
     * builds (`PlanSpec.taper`).
     */
    fun taperFollowsLoad(raceDistanceM: Double): Boolean = false

    fun bands(vdot: Double): MethodBands

    /** The VDOT a plan's own [paces] (sec/mi by zone) imply under this method, null when they label no band it reads. */
    fun vdotFromPaces(paces: Map<Zone, PaceBand>): Double?

    /** Race distances other than the goal race whose predicted pace sets a band, so the anchor must resolve over each. */
    val bandRaceDistancesM: List<Double> get() = emptyList()

    /**
     * The race step's band: the race pace [vdot] predicts over [raceDistanceM], [RACE_PACE_SPREAD] either side, so
     * its midpoint is the predicted pace. A race is run at race pace, not at the nearest training band.
     */
    fun raceBand(
        vdot: Double,
        raceDistanceM: Double,
    ): PaceBand = Vdot.racePaceSecPerMi(vdot, raceDistanceM).let { PaceBand(it * (1 - RACE_PACE_SPREAD), it * (1 + RACE_PACE_SPREAD)) }
}

/** Share of the predicted race pace a race band spans either side of it. */
private const val RACE_PACE_SPREAD = 0.01

// Shared by both methods (`R/AGENTS.md` §6 rules 2 and 3): 35% long run with two exceptions, 30 min at threshold.
private const val LONG_RUN_MAX_SHARE = 0.35
private const val LONG_RUN_EXCEPTION_ALLOWANCE = 2
private const val THRESHOLD_MAX_MINUTES = 30

// The race-taper windows (`R/AGENTS.md` §6 rule 5; `R/docs/BOOK_FINDINGS.md` §5.7's ~5-day taper): no long run in
// the 6 days before the race for either method.
private const val LONG_RUN_MIN_DAYS_BEFORE_RACE = 6L

/** Daniels' Running Formula, distance-based: per-session T/I/R caps and one quality day a week. */
data class DanielsMethod(
    override val longRunMaxShare: Double = LONG_RUN_MAX_SHARE,
    override val longRunExceptionAllowance: Int = LONG_RUN_EXCEPTION_ALLOWANCE,
    override val sessionZoneCaps: Map<Zone, Double> = mapOf(Zone.T to 0.10, Zone.I to 0.08, Zone.R to 0.05),
    override val thresholdMaxSecPerSession: Int = THRESHOLD_MAX_MINUTES * SECONDS_PER_MINUTE,
    override val injuryLongRunCut: Double = 2 * METERS_PER_MILE,
    override val easyRunMinimum: Double = METERS_PER_MILE,
) : TrainingMethod {
    override val id = MethodId.DANIELS
    override val volumeUnit = VolumeUnit.DISTANCE_M
    override val titleStyle = TitleStyle.DISTANCE
    override val citation = "Daniels' Running Formula"
    override val thresholdZone = Zone.T
    override val longRunMinDaysBeforeRace = LONG_RUN_MIN_DAYS_BEFORE_RACE

    // No T, I or R session in the 4 days before the race.
    override val qualityMinDaysBeforeRace = 4L

    // Daniels' Running Formula ch. 16: three weeks on, then an easier fourth.
    override val defaultDownWeekEvery = 3

    // `R/AGENTS.md` §6 rule 6: the second quality day is the first thing that breaks these runners.
    override fun maxQualitySessionsPerWeek(runsPerWeek: Int): Int = 1

    // A 10K or shorter tapers in race week alone, which keeps one T session about 4 days out and easy days before the
    // race (Daniels' Running Formula ch. 13, phase IV race weeks); a 15K or half over the week before race week and race
    // week (Pfitzinger, Faster Road Racing ch. 6, Table 6.1); a marathon over the two weeks before race week and race
    // week (Advanced Marathoning ch. 6, at the app's gentler shares).
    override fun taperShape(
        raceDistanceM: Double,
        weeklyVolume: Double,
    ): TaperShape {
        val weeks =
            when {
                raceDistanceM < FIFTEEN_K_M -> emptyList()
                raceDistanceM <= HALF_MARATHON_M -> listOf(HALF_TAPER_SHARE)
                else -> MARATHON_TAPER_SHARES
            }
        return TaperShape(weeks, RACE_WEEK_SHARE, raceWeek(raceDistanceM))
    }

    override fun raceWeek(raceDistanceM: Double): RaceWeekShape =
        if (raceDistanceM < FIFTEEN_K_M) RaceWeekShape(sessions = 1) else RaceWeekShape.EASY

    override fun bands(vdot: Double): MethodBands {
        val z = Vdot.zones(vdot)
        return MethodBands(z.e, z.m, z.t, z.i, z.r, subT3 = null, subT6 = null, subT10 = null, rest = z.rest)
    }

    // The T band's middle, else the I band's.
    override fun vdotFromPaces(paces: Map<Zone, PaceBand>): Double? =
        paces[Zone.T]?.let { Vdot.fromPace(it.midSecPerMi, ZonePoint.T) }
            ?: paces[Zone.I]?.let { Vdot.fromPace(it.midSecPerMi, ZonePoint.I) }

    private companion object {
        // Faster Road Racing Table 6.1's second week before a 15K or half: 30-40% less; the smaller cut keeps the most
        // fitness.
        const val HALF_TAPER_SHARE = 0.7

        // SPEC AC 55's marathon taper weeks F-2 and F-1, an app default gentler than Advanced Marathoning ch. 6, which
        // cuts 20-30%, then 40%, then 60% in race week.
        val MARATHON_TAPER_SHARES = listOf(0.88, 0.76)

        // SPEC AC 55: race week's easy running is half the peak (Faster Road Racing Table 6.1: 40-60% less in race week).
        const val RACE_WEEK_SHARE = 0.5
    }
}

/**
 * Copeland's Norwegian Singles, time-based: sub-threshold reps instead of T/I/R, so no per-zone caps. Sub-T bands
 * span a VDOT race pace to 2% slower (SPEC "Singles pace source"); easy and rest are Daniels'.
 */
data class SinglesMethod(
    override val longRunMaxShare: Double = LONG_RUN_MAX_SHARE,
    override val longRunExceptionAllowance: Int = LONG_RUN_EXCEPTION_ALLOWANCE,
    override val sessionZoneCaps: Map<Zone, Double> = emptyMap(),
    override val thresholdMaxSecPerSession: Int = THRESHOLD_MAX_MINUTES * SECONDS_PER_MINUTE,
    override val injuryLongRunCut: Double = INJURY_LONG_RUN_CUT_SEC,
    override val easyRunMinimum: Double = SINGLES_MINIMUM_RUN_SEC,
) : TrainingMethod {
    override val id = MethodId.SINGLES
    override val volumeUnit = VolumeUnit.TIME_SEC
    override val titleStyle = TitleStyle.MINUTES
    override val citation = "Copeland, The Norwegian Singles Method"
    override val thresholdZone = Zone.SUB_T
    override val bandRaceDistancesM = listOf(FIFTEEN_K_M, HALF_MARATHON_M, SUB_T10_RACE_M)
    override val longRunMinDaysBeforeRace = LONG_RUN_MIN_DAYS_BEFORE_RACE

    // Copeland keeps a sharpener 2 days out; only the day before the race is clear of sub-T work (SPEC AC 18).
    override val qualityMinDaysBeforeRace = 2L

    // Copeland schedules none; every fourth week is the least frequent book option (Run Faster ch. 7).
    override val defaultDownWeekEvery = 4

    // Three sub-T days need six or more run days (`R/docs/BOOK_FINDINGS.md` §5.9).
    override fun maxQualitySessionsPerWeek(runsPerWeek: Int): Int = if (runsPerWeek <= TWO_SESSION_MAX_RUNS) 2 else 3

    // Copeland's tapers are short and sharp, as his training carries little fatigue to shed (ch. 5). A 5K is a workout
    // day: the race takes one sub-T day of an otherwise normal week (ch. 4). A 10K or half tapers in race week alone, by
    // Tables 3.3 and 3.5: a normal session early in the week, a sharpener 2-3 days out and only the last easy runs cut.
    // A marathon, sharp too (ch. 6), takes longer the higher the weekly hours it tapers from ([marathonTaperWeeks]).
    override fun taperShape(
        raceDistanceM: Double,
        weeklyVolume: Double,
    ): TaperShape {
        val weeks = if (raceDistanceM <= HALF_MARATHON_M) emptyList() else List(marathonTaperWeeks(weeklyVolume)) { MARATHON_TAPER_SHARE }
        return TaperShape(weeks, RACE_WEEK_SHARE, raceWeek(raceDistanceM))
    }

    override fun raceWeek(raceDistanceM: Double): RaceWeekShape =
        when {
            raceDistanceM <= FIVE_K_M -> FIVE_K_RACE_WEEK
            raceDistanceM < FIFTEEN_K_M -> TEN_K_RACE_WEEK
            raceDistanceM <= HALF_MARATHON_M -> HALF_RACE_WEEK
            else -> RaceWeekShape.EASY
        }

    override fun taperFollowsLoad(raceDistanceM: Double): Boolean = raceDistanceM > HALF_MARATHON_M

    /**
     * The taper weeks before race week of a marathon tapering from a peak week of [weeklySec]: Copeland ch. 5, after
     * Morton (1994) and Busso (2005), tapers about 7 days at [SHORT_TAPER_HOURS] a week or less and about 14 at
     * [LONG_TAPER_HOURS] or more; the days between follow the hours linearly (app default). Race week holds the first 7
     * days, and the rest round to whole weeks before it.
     */
    private fun marathonTaperWeeks(weeklySec: Double): Int {
        val hours = weeklySec / SECONDS_PER_HOUR
        val load = ((hours - SHORT_TAPER_HOURS) / (LONG_TAPER_HOURS - SHORT_TAPER_HOURS)).coerceIn(0.0, 1.0)
        val days = SHORT_TAPER_DAYS + load * (LONG_TAPER_DAYS - SHORT_TAPER_DAYS)
        return ((days - DAYS_PER_WEEK) / DAYS_PER_WEEK).roundToInt()
    }

    override fun bands(vdot: Double): MethodBands {
        val z = Vdot.zones(vdot)
        return MethodBands(
            e = z.e,
            m = null,
            t = null,
            i = null,
            r = null,
            subT3 = subT(vdot, FIFTEEN_K_M),
            subT6 = subT(vdot, HALF_MARATHON_M),
            subT10 = subT(vdot, SUB_T10_RACE_M),
            rest = z.rest,
        )
    }

    // Singles easy is Daniels' easy, so the easy band's fast edge gives the VDOT.
    override fun vdotFromPaces(paces: Map<Zone, PaceBand>): Double? =
        paces[Zone.E]?.let { Vdot.fromPace(it.fastSecPerMi, ZonePoint.E_FAST) }

    private fun subT(
        vdot: Double,
        raceDistanceM: Double,
    ): PaceBand = Vdot.racePaceSecPerMi(vdot, raceDistanceM).let { PaceBand(it, it * SUB_T_SLOW_FACTOR) }

    private companion object {
        // Copeland: no run under 20 minutes.
        const val SINGLES_MINIMUM_RUN_SEC = 1200.0

        // SPEC "Rule 8 action amounts": an injury takes 20 minutes off the long run.
        const val INJURY_LONG_RUN_CUT_SEC = 1200.0
        const val TWO_SESSION_MAX_RUNS = 5

        // The sharpener's reps (Tables 3.3, 3.5: 6-8 x 3 min; the fewest, in a taper; app default walk as the 3-minute
        // sub-T reps'), 2-3 days before the race.
        const val SHARPENER_REPS = 6
        const val SHARPENER_REP_SEC = 180
        const val SHARPENER_WALK_SEC = 60
        val SHARPENER_DAYS = 2..3
        const val SUB_T_SLOW_FACTOR = 1.02

        // The 10-minute rep's race-pace equivalent.
        const val SUB_T10_RACE_M = 30000.0

        // An easy-only race week's running (a marathon's, or one around time away): 60% of the peak (SPEC AC 55; app
        // default).
        const val RACE_WEEK_SHARE = 0.6

        // Copeland ch. 4: a 5K counts as one of the week's sub-T days, the rest of the week as normal, the long run kept as
        // usual; app default: when its day is at least 2 days before the race, the day before staying clear as for a session.
        const val FIVE_K_LONG_RUN_DAYS_BEFORE = 2
        val FIVE_K_RACE_WEEK = RaceWeekShape(sessions = null, easyCuts = emptyList(), longRunDaysBefore = FIVE_K_LONG_RUN_DAYS_BEFORE)

        // Table 3.3: a normal Tuesday workout; Thursday 6-8 x 3 min around half-marathon pace, the last 2 at goal 10K
        // pace; Friday and Saturday's easy runs 30% and 40% shorter.
        val TEN_K_RACE_WEEK =
            RaceWeekShape(
                sessions = 1,
                sharpener = Sharpener(SHARPENER_REPS, SHARPENER_REP_SEC, SHARPENER_WALK_SEC, HALF_MARATHON_M, 2, SHARPENER_DAYS),
                easyCuts = listOf(0.4, 0.3),
            )

        // Table 3.5: a Tuesday workout; Wednesday's easy run 20% shorter; Thursday 6-8 x 3 min around marathon pace, the
        // last 2-3 at goal half pace; Friday and Saturday's easy runs 40% shorter. The method has no marathon-pace band, so
        // the reps run at its slowest, the 10-minute reps' 30K pace, a little quicker (app choice).
        val HALF_RACE_WEEK =
            RaceWeekShape(
                sessions = 1,
                sharpener = Sharpener(SHARPENER_REPS, SHARPENER_REP_SEC, SHARPENER_WALK_SEC, SUB_T10_RACE_M, 2, SHARPENER_DAYS),
                easyCuts = listOf(0.4, 0.4, 0.2),
            )

        // A marathon's week before race week, cut at once as Copeland's sharp taper is (ch. 6; app default amount).
        const val MARATHON_TAPER_SHARE = 0.7
        const val SHORT_TAPER_HOURS = 6.0
        const val LONG_TAPER_HOURS = 10.0
        const val SHORT_TAPER_DAYS = 7.0
        const val LONG_TAPER_DAYS = 14.0
    }
}

fun methodFor(id: MethodId): TrainingMethod =
    when (id) {
        MethodId.DANIELS -> DanielsMethod()
        MethodId.SINGLES -> SinglesMethod()
    }

/** The method a plan's own [paces] (sec/mi by zone) imply: Singles for sub-T work without T, else Daniels. */
fun methodImpliedBy(paces: Map<Zone, PaceBand>): TrainingMethod =
    if (Zone.SUB_T in paces && Zone.T !in paces) SinglesMethod() else DanielsMethod()
