package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A generated plan, workouts in day order; every pace is from [bands] except the race's [TrainingMethod.raceBand].
 * [weeks] lists every week through race week; [longestWeek1Run] is full week 1's longest run when the per-run guard
 * shortened a week-1 run (SPEC AC 61), else null. [intent] is what the plan meant its weeks to be, which the rules
 * judge it by (SPEC AC 178). [laterRaceNote] is set when a return from time away runs into the peak and taper (AC 46).
 */
data class GeneratedPlan(
    val spec: PlanSpec,
    val bands: MethodBands,
    val workouts: List<PlannedWorkout>,
    val weeks: List<PlannedWeek>,
    val longestWeek1Run: Double?,
    val intent: PlanIntent = PlanIntent.NONE,
    val laterRaceNote: LaterRaceNote? = null,
) {
    fun weekVolume(weekIndex: Int): Double = workouts.volumeIn(weekIndex)

    /** The folder the plan will be written to, as the preview reads it before any folder exists. */
    val previewFolder: FolderSnapshot get() = FolderSnapshot(PREVIEW_FOLDER_ID, spec.name, spec.folderStart)

    /** The workouts as [previewFolder] holds them once written: ids from 1 in day order. */
    fun written(): List<PlanWorkout> =
        workouts.mapIndexed { i, w -> PlanWorkout(i + 1L, PREVIEW_FOLDER_ID, w.day, w.name, w.description, WorkoutDoc(w.steps)) }

    companion object {
        /** The id the preview's folder and workouts are read under; no folder exists until the plan is created. */
        const val PREVIEW_FOLDER_ID = 0L
    }
}

private fun List<PlannedWorkout>.volumeIn(weekIndex: Int): Double = filter { it.weekIndex == weekIndex }.sumOf { it.volume }

/** Weekdays every training week runs on, the quality days among them, and the race week's easy days before the race. */
internal data class Schedule(
    val runDays: List<DayOfWeek>,
    val qualityDays: List<DayOfWeek>,
    val raceWeekEasyDays: List<DayOfWeek>,
)

/** Deterministic plan generation from a validated spec; every week reads the same method bands (AC 75, 155). */
object PlanGenerator {
    /** The largest ceiling, in either unit, a plan is built for: far above any runner, still clear of overflow. */
    const val LARGEST_CEILING = 1.0e6

    fun generate(spec: PlanSpec): GeneratedPlan {
        val layout = checkedLayout(spec)
        require(layout.fits()) { "Ceiling ${spec.volumeCeiling} does not fit the plan; see PlanRequestValidator.minimumCeiling" }
        return planOf(spec, layout)
    }

    /** [spec]'s plan when it fits its ceiling ([fitsAt]), laid out once; else null. */
    fun generateIfFits(spec: PlanSpec): GeneratedPlan? = checkedLayout(spec).takeIf { it.fits() }?.let { planOf(spec, it) }

    /** [spec]'s layout; `R/AGENTS.md` §7: a builder refuses a plan whose start, race date and length disagree. */
    private fun checkedLayout(spec: PlanSpec): Layout {
        val raceDate = spec.raceDate
        require(raceDate == null || spec.weeks == planWeeks(spec.startDate, raceDate)) {
            "Plan start ${spec.startDate}, race $raceDate and ${spec.weeks} weeks disagree"
        }
        return layout(spec)
    }

    /**
     * Whether every week of [plan] that its time away touches keeps at most n − k of n of [unheld]'s, the same plan
     * without its time away, k of its n run days away (SPEC AC 29, 209); race week leaves out the race.
     */
    fun keepsAwayShare(
        plan: GeneratedPlan,
        unheld: GeneratedPlan,
    ): Boolean {
        val spec = plan.spec
        val days = schedule(spec)
        val away =
            spec.availability
                .awayStretches()
                .flatMap { it.dates }
                .toSet()
        val raceWeek = spec.raceDate?.let { spec.weeks - 1 }
        return (spec.leadInWeeks until spec.weeks).all { week ->
            val runDays = if (week == raceWeek) days.raceWeekEasyDays else days.runDays
            val awayDays = runDays.count { spec.folderStart.plus(week, DateTimeUnit.WEEK).plus(it.ordinal, DateTimeUnit.DAY) in away }
            if (awayDays == 0) return@all true
            val volume = { p: GeneratedPlan ->
                p.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
            }
            volume(plan) <= volume(unheld) * (runDays.size - awayDays) / runDays.size + VolumeMath.VOLUME_EPSILON
        }
    }

    private fun planOf(
        spec: PlanSpec,
        layout: Layout,
    ): GeneratedPlan {
        val raceDate = spec.raceDate
        val workouts = layout.workouts().map { layout.plan.planned(it) }.sortedBy { it.day }
        val levels = layout.plan.levels
        val downWeeks =
            layout.training
                .filter { it.downWeek }
                .map { it.index }
                .toSet()
        val weeks =
            (0 until spec.weeks).map { index ->
                val fullWeek = spec.fullWeekOf(index)
                PlannedWeek(
                    index = index,
                    fullWeek = fullWeek,
                    phase = fullWeek?.let { phase(it, spec, levels) },
                    downWeek = index in downWeeks,
                    volume = workouts.volumeIn(index),
                )
            }
        // A Post-race plan that starts in its last recovery week's partial lead-in has no full week 1.
        val longestWeek1Run = layout.training.getOrNull(spec.weekIndex(1))?.let(layout.plan::guardedLongestRun)
        val intent =
            layout.plan.intent.copy(
                planType = spec.goal.type,
                taperWeeks = spec.taper?.weeks,
                raceWeek = spec.taper?.raceWeek,
                downWeekIndexes = downWeeks,
                replacedLongestRuns = layout.plan.builtLongestRuns.filterKeys { it in downWeeks },
                replacedVolumes = layout.plan.builtVolumes.filterKeys { it in downWeeks },
                limitedWeekdays = spec.limitedWeekdays,
                runCaps = layout.plan.runCaps(),
                levels = WeekLevels(spec.currentVolume, levels),
                builtOn = spec.builtOn,
                recoveryFrom = (spec.goal as? PlanGoal.PostRace)?.race?.raceDate,
                recoveryDistanceM = (spec.goal as? PlanGoal.PostRace)?.race?.raceDistanceM,
                danielsMaxRun = layout.plan.danielsMaxRun,
                guardHeldWeeks = layout.plan.guardHeldWeeks,
            )
        val laterRaceNote =
            raceDate?.let {
                LaterRaceNote.forPeak(
                    it,
                    spec.folderStart.plus(spec.peakWeekIndex, DateTimeUnit.WEEK),
                    intent.returnWindows(spec.startDate),
                )
            }
        return GeneratedPlan(spec, layout.plan.bands, workouts, weeks, longestWeek1Run, intent, laterRaceNote)
    }

    /**
     * In a race plan, BASE before the first level rise, BUILD until the week before the peak, PEAK at week B, TAPER after
     * it; BASE throughout a plan without a race (SPEC AC 111, 118).
     */
    private fun phase(
        fullWeek: Int,
        spec: PlanSpec,
        levels: List<Double>,
    ): PlanPhaseName =
        when {
            !spec.goal.type.hasRace -> PlanPhaseName.BASE
            fullWeek > spec.buildWeeks -> PlanPhaseName.TAPER
            fullWeek == spec.buildWeeks -> PlanPhaseName.PEAK
            levels[fullWeek - 1] > levels.first() -> PlanPhaseName.BUILD
            else -> PlanPhaseName.BASE
        }

    /**
     * The safe-ramp peak: [spec]'s week-B volume before away scaling, built with no effective ceiling, so only the
     * progression rule and the per-run guard bound it (SPEC AC 44, 54, 144). Read from the built weeks whether or not
     * the plan fits, so the validator can ask it of any spec; a race plan keeps its own taper ([PlanSpec.withTaperKept]),
     * so its week B is the same. A race plan too short for a build week never rises above
     * full week 1's level, the current volume, so that is its peak; so is a Maintenance plan's, which holds there (AC 119),
     * and a Post-race plan's V_race.
     */
    fun safeRampPeak(spec: PlanSpec): Double =
        when (spec.goal.type) {
            PlanType.RACE, PlanType.BASE ->
                if (spec.buildWeeks == 0) {
                    spec.currentVolume
                } else {
                    layout(spec.withTaperKept().copy(volumeCeiling = LARGEST_CEILING)).training[spec.peakWeekIndex].unscaled.volume
                }
            PlanType.MAINTENANCE, PlanType.POST_RACE -> spec.currentVolume
        }

    /**
     * [spec]'s peak, week B's volume before away scaling, as built at its own ceiling; its current volume when it has no
     * build week. A load-following taper is sized from it (`PlanSpec.taper`).
     */
    fun peakVolume(spec: PlanSpec): Double =
        if (spec.buildWeeks == 0) spec.currentVolume else layout(spec).training[spec.peakWeekIndex].unscaled.volume

    /**
     * The ceiling below which [fitsAt] never holds for [spec]: every full week runs the long run and at least one easy
     * run, each at least the method minimum, so no smaller ceiling holds such a week.
     */
    fun ceilingFloor(spec: PlanSpec): Double = MIN_NON_QUALITY_RUNS * spec.method.easyRunMinimum

    /**
     * The spike guard's limit on the first run of [spec]'s plan, built at no ceiling and without its time away, that is
     * over it: the athlete's recent runs hold that run under the method's shortest, so no ceiling fits the plan
     * ([RunSpikeGuard]). Null when every run keeps the guard, when the limit is no shorter than the method's shortest run
     * (some other limit keeps the plan from fitting), or when the plan fits at no ceiling without the guard either.
     */
    fun spikeBlockedLimit(spec: PlanSpec): Double? {
        val unbounded = spec.copy(volumeCeiling = LARGEST_CEILING, availability = PlanAvailability.NONE)
        if (!layout(unbounded, spikeGuard = false).fits()) return null
        return layout(unbounded).let { it.plan.firstSpike(it.workouts()) }?.takeIf { it < spec.method.easyRunMinimum }
    }

    /**
     * Whether [spec]'s plan fits within [ceiling]: every run keeps the method minimum, no run passes the long-run
     * share, sessions fit their caps and race week still tapers.
     */
    fun fitsAt(
        spec: PlanSpec,
        ceiling: Double,
    ): Boolean = layout(spec.copy(volumeCeiling = ceiling)).fits()

    private fun layout(
        spec: PlanSpec,
        spikeGuard: Boolean = RunSpikeGuard.generating,
    ): Layout {
        val builder =
            when (spec.method.id) {
                MethodId.DANIELS -> DanielsPlanBuilder
                MethodId.SINGLES -> SinglesPlanBuilder
            }
        return PlanContext(spec, spec.method.bands(spec.anchorVdot), schedule(spec), builder, spikeGuard).layout()
    }
}

/** A workout before it is titled and encoded; [session] marks a session its method runs easy ([MethodPlanBuilder.asEasy]). */
internal data class Draft(
    val date: LocalDate,
    val kind: WorkoutKind,
    val steps: List<StepNode>,
    val note: String?,
    val volume: Double,
    val session: Boolean = false,
)

/**
 * A built training week. [qualityDays] are the days that got a session; [runLimit] is the per-run guard it was built
 * under, or null; [downWeek] marks a placed down week. [unscaled] is the week as built before its away and held days
 * changed it, the week itself when none did.
 */
internal class Week(
    val index: Int,
    val workouts: List<Draft>,
    val qualityDays: List<DayOfWeek>,
    val runLimit: Double?,
    val downWeek: Boolean = false,
    beforeAway: Week? = null,
) {
    val volume: Double = workouts.sumOf { it.volume }
    val unscaled: Week = beforeAway ?: this
}

/**
 * Which days of a week carry the long run (null: none), the quality sessions and the pre-race shakeouts; [runCap] in
 * whole units caps every run instead of the long-run share of the week (the taper week, the lead-in, race week).
 * [raceWeekDays] are race week's easy days, in weekday order: a week given them runs only on them and keeps those
 * nearest the race when it keeps fewer. [longCap] in whole units caps the long run on top of every other cap (a down
 * week's). [held] keeps the week's runs off its skipped days, caps its held days' runs and keeps their extra off its
 * plain days ([HeldDays]).
 */
internal data class Roles(
    val long: DayOfWeek?,
    val quality: List<DayOfWeek>,
    val shakeouts: List<DayOfWeek> = emptyList(),
    val runCap: Int? = null,
    val raceWeekDays: List<DayOfWeek>? = null,
    val longCap: Int? = null,
    val held: Held = Held.NONE,
)

/**
 * A week's runs in whole units, chosen before any is built: [sessions] on [qualityDays], the [long] run's day and
 * units (null: none) and each kept [easy] day's units. [spare] units pad the sessions, none past [runCap]. [holds]
 * when every run keeps the method minimum. [capped] units are what the held days' caps took off their easy runs.
 * [capBound] when a Daniels cap, its longest run or the Upper band's share, is what holds the long run ([DanielsBands]).
 */
private class Shape(
    val sessions: List<List<StepNode>>,
    val qualityDays: List<DayOfWeek>,
    val long: Pair<DayOfWeek, Int>?,
    val easy: List<Pair<DayOfWeek, Int>>,
    val spare: Int,
    val runCap: Int,
    val holds: Boolean,
    val capped: Int = 0,
    val capBound: Boolean = false,
)

/**
 * One method's part of plan construction: its quality sessions, race-week budget and easy step. The volume curve, week
 * skeleton, rounding unit ([PlanContext.unit]), the taper before the race and race week are shared ([PlanContext]).
 */
internal interface MethodPlanBuilder {
    /** Text line above every easy and long run, or null. */
    val easyNote: String?

    /** An easy step of [units] whole rounding units ([PlanContext.unit]) of [plan], at its easy band. */
    fun easy(
        units: Int,
        plan: PlanContext,
    ): LeafStep

    /**
     * [count] quality sessions, at least one, for full week [fullWeek] (week 1 is the first), sized for [target]: empty
     * when the method plans none that week, null when it plans some but none fits.
     */
    fun sessions(
        plan: PlanContext,
        fullWeek: Int,
        count: Int,
        target: Double,
    ): List<List<StepNode>>?

    /** Steps added to one easy run of full week [fullWeek] (null: the lead-in), and that run's day; null for none. */
    fun extra(
        plan: PlanContext,
        fullWeek: Int?,
    ): Pair<DayOfWeek, StepNode>? = null

    /**
     * The hill sprints one easy run of a Base plan's full week [fullWeek] carries (SPEC AC 115), the week being its
     * [hillWeek]th to carry them (0: the first) and holding [easyRuns] easy runs besides the long run; null for a week
     * that carries none, and for a method without them (AC 117).
     */
    fun hillSprints(
        fullWeek: Int,
        hillWeek: Int,
        easyRuns: Int,
        bands: MethodBands,
    ): StepNode? = null

    /** The strides one easy run of a Post-race plan's last recovery week carries (SPEC AC 126); null for a method without them. */
    fun strides(bands: MethodBands): StepNode? = null

    /**
     * [steps], a session of full week [fullWeek] as built, run easy instead when the method holds no such session that
     * week; null to keep it a session.
     */
    fun asEasy(
        plan: PlanContext,
        fullWeek: Int,
        steps: List<StepNode>,
    ): List<StepNode>? = null

    /**
     * The most race week's runs before the race may total by the method's own shape, given the plan's peak, the last
     * training week's and the race's volume; every race week is also held to the ceiling and to its [raceWeekBudget].
     */
    fun raceWeekBound(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double

    /**
     * What race week's runs before the race total at most, within [raceWeekBound], given the plan's [peak] week and the
     * race's volume: by default (Daniels, after Pfitzinger) its share of the peak counts its race (AC 55), so its runs
     * take what the race leaves of [TaperShape.raceWeekShare] of the peak.
     */
    fun raceWeekBudget(
        plan: PlanContext,
        peak: Week,
        raceVolume: Double,
    ): Double = plan.taper.raceWeekShare * peak.volume - raceVolume

    /** The steps of a race-week [sharpener] whose last reps run at [goalBand]; null for a method without one. */
    fun sharpener(
        plan: PlanContext,
        sharpener: Sharpener,
        goalBand: PaceBand,
    ): List<StepNode>? = null

    /**
     * Whether the method's own weekly-volume shape holds; [weekVolumes] ends with race week, [peak] is the peak week's
     * position in it, and the weeks at the [exempt] positions, which are built around time away, are left out of it
     * (SPEC AC 182).
     */
    fun shapeHolds(
        weekVolumes: List<Double>,
        peak: Int,
        exempt: Set<Int>,
    ): Boolean = true
}

/** Every method's long run starts at this share of its week's target and grows only to fit the easy runs under it. */
internal const val LONG_RUN_SHARE = 0.30

// The long run plus at least one easy run, so quality days never fill a week.
private const val MIN_NON_QUALITY_RUNS = 2

// Half a unit over a whole number of units, so a week's floor ([VolumeMath.floorUnits]) keeps every one of them.
private const val HALF_UNIT = 0.5

/**
 * One spec's plan under construction: the shared week skeleton, taper and race week around a method's builder, keeping
 * the single-run spike guard ([RunSpikeGuard]) unless [spikeGuard] is off, to see what a plan would be without it.
 */
internal class PlanContext(
    val spec: PlanSpec,
    val bands: MethodBands,
    val schedule: Schedule,
    private val builder: MethodPlanBuilder,
    private val spikeGuard: Boolean = RunSpikeGuard.generating,
) {
    private val volumeUnit = spec.method.volumeUnit

    /** Whole amount every run is sized in: a tenth of the plan's distance unit, or a minute ([ProgressionRule.roundingUnit]). */
    val unit = ProgressionRule.roundingUnit(volumeUnit, spec.distanceUnit)

    /** The race plan's taper ([PlanSpec.taper]); only a plan with a race reads it. */
    val taper: TaperShape get() = checkNotNull(spec.taper) { "A plan without a race has no taper" }

    /** How far a week's floored runs may fall short of its target, the tolerance rule 1 allows too. */
    val roundingLoss = ProgressionRule.roundingTolerance(volumeUnit)
    private val shakeoutUnits = VolumeMath.ceilUnits(spec.method.easyRunMinimum, unit)

    /** The plan's intent before its down weeks are placed: the away and limited stretches it is built around. */
    val intent =
        PlanIntent(
            awayStretches = spec.availability.awayStretches(),
            limitedStretches = spec.availability.limitedStretches(),
            cappedStretches =
                stretchesOf(
                    spec.availability.days
                        .filterValues { it.availability == Availability.LIMITED && it.capSec != null }
                        .keys,
                ),
        )

    /** The week indexes holding a day of an away or limited stretch or a return window ([PlanIntent.heldWeekIndexes]). */
    private val heldWeeks = intent.heldWeekIndexes(spec.folderStart, spec.startDate)

    /** The return window after each away stretch (SPEC AC 30–34, 213). */
    private val returnWindows = intent.returnWindows(spec.startDate)

    /**
     * Each full week's volume as the last pass of [progressionWeeks] builds it, a down week's the week it replaced, and
     * the last training week's once tapered: what V_pre reads (AC 35), which a plan's intent keeps for its down weeks so
     * an Away card reads V_pre alike (AC 66).
     */
    val builtVolumes = mutableMapOf<Int, Double>()

    /**
     * Each full week's longest run as [progressionWeeks] builds it, before down weeks replace any: what guards the runs
     * after a down week, which a plan's intent keeps for rule 1 (AC 95, 99).
     */
    val builtLongestRuns = mutableMapOf<Int, Double>()

    /**
     * The weeks, holding no day [heldWeeks] holds, that the spike guard held under their build because time away or a
     * down week left the runs before them shorter ([guarded]): built around time away too, so [fits] leaves them out of
     * the plan's shape and long-run share as it does the weeks holding it.
     */
    private val spikeHeldWeeks = mutableSetOf<Int>()

    // Whether the last [guarded] call built its week again under a limit the guard lowered.
    private var guardLowered = false

    // Whether [guarded] folds the guard in: off while the progression's shape bounds are first settled without it.
    private var guarding = spikeGuard

    /** [spikeHeldWeeks] once the plan is built, which its intent stores so the analysis leaves them out as [fits] does. */
    val guardHeldWeeks: Set<Int> get() = spikeHeldWeeks.toSet()

    /** Which days the plan's time away, limited days, limited weekdays and return windows hold, and how. */
    private val heldDays =
        HeldDays(spec, schedule, returnWindows, heldWeeks, builtVolumes, shakeoutUnits, bands.e.slowSecPerMi)

    /**
     * A training week's roles: the long run on its day and the schedule's quality sessions, both moved off the run
     * pattern's limited weekdays, whose runs every week caps (SPEC AC 58).
     */
    private val fullWeekRoles =
        if (spec.limitedWeekdays.isEmpty()) {
            Roles(
                spec.longRunDay,
                schedule.qualityDays,
            )
        } else {
            rolesAround(heldDays.weekdays)
        }

    /** One run's share of a build rise and of the per-run guard's headroom (SPEC AC 48, 56). */
    val perSessionStep = ProgressionRule.perSessionStep(volumeUnit, bands.e.fastSecPerMi)

    /**
     * The progression rule's unguarded levels for every full week, from the spec's basis (SPEC AC 144, 150), or the
     * current volume for each when the plan holds there ([PlanType.rises], AC 119); the build reads weeks 1..B, and a
     * plan's intent keeps them all for rule 1 (AC 218).
     */
    val levels: List<Double> =
        if (spec.goal.type.rises) {
            ProgressionRule.levels(
                spec.currentVolume,
                spec.basis.regainVolume,
                spec.runsPerWeek,
                perSessionStep,
                spec.fullWeeks,
                spec.buildHoldWeeks,
                NewTerritory.peakWeek(spec),
                // A Post-race plan's rebuild after its recovery is exempt from the build-rise cap.
                riseCapped = ProgressionRule.riseCapping && spec.goal.type != PlanType.POST_RACE,
            )
        } else {
            List(spec.fullWeeks) { spec.currentVolume }
        }

    private val baselineRun =
        ProgressionRule.baselineRun(
            spec.basis.recentLongestRun,
            spec.currentVolume,
            spec.runsPerWeek,
            floor = spec.basis.currentVolumeEdited,
            roundingStep = ProgressionRule.volumeStep(volumeUnit),
            minimumRun = spec.method.easyRunMinimum,
        )

    // Daniels' mileage bands ([DanielsBands]); every other method builds as it is.
    private val danielsBands = spec.method.id == MethodId.DANIELS

    /**
     * The longest run a Daniels week holds, in whole units ([DanielsBands.maxRun]): 150 minutes at easy pace, but never so
     * short that the plan's runs cannot hold the current volume (user decision 2026-12-09).
     */
    private val maxRunUnits =
        maxOf(
            VolumeMath.wholeUnits(DanielsBands.paceMaxRun(bands.e.slowSecPerMi), unit),
            VolumeMath.ceilUnits(spec.currentVolume / spec.runsPerWeek, unit),
        )

    /** The weekly target each full week's band is read from, by week index: a build week's, a taper week the peak's. */
    private val bandVolumes = mutableMapOf<Int, Double>()

    /**
     * The weekly volume week [index]'s Daniels band is read from: its own target, the lead-in full week 1's, race week
     * the peak's; null for a plan that builds no week to a target (Post-race).
     */
    private fun bandVolume(index: Int): Double? =
        bandVolumes[index]
            ?: (if (index < spec.leadInWeeks) bandVolumes[spec.weekIndex(1)] else null)
            ?: bandVolumes[spec.peakWeekIndex]

    /** Whether week [index] of a Daniels plan is in the Upper band ([DanielsBands.UPPER_FROM_M] and more). */
    private fun upperWeek(index: Int): Boolean =
        danielsBands && (bandVolume(index) ?: 0.0) >= DanielsBands.UPPER_FROM_M - VolumeMath.VOLUME_EPSILON

    /** Whether full week [fullWeek] of a Daniels plan is in the Starter band (under [DanielsBands.STARTER_BELOW_M]). */
    fun starterWeek(fullWeek: Int): Boolean =
        danielsBands && bandVolume(spec.weekIndex(fullWeek))?.let { it < DanielsBands.STARTER_BELOW_M - VolumeMath.VOLUME_EPSILON } == true

    /** A Daniels plan's longest run in metres ([DanielsBands.maxRun]), which its intent keeps; null for another method. */
    val danielsMaxRun: Double? get() = (maxRunUnits * unit).takeIf { danielsBands }

    /** The most a week's runs reach, each at [limit] in whole units: [target]'s per-run term under the spike guard. */
    private fun reachable(limit: Double): Double = spec.runsPerWeek * wholeUnits(limit) * unit

    /** The longest any run may be, given [previousRuns], the run volumes of every earlier plan week (SPEC AC 56). */
    fun perRunLimit(previousRuns: List<Double>): Double =
        ProgressionRule.perRunLimit(baselineRun, previousRuns.maxOrNull() ?: 0.0, perSessionStep)

    /**
     * Full week [fullWeek]'s target, for weeks 1..B: the least of the ceiling, the week's [level] and the week's runs
     * each at [perRunLimit] after [previousRuns] (SPEC AC 44, 52, 119, 144).
     */
    fun target(
        fullWeek: Int,
        previousRuns: List<Double>,
    ): Double {
        val target = minOf(spec.volumeCeiling, levels[fullWeek - 1], spec.runsPerWeek * perRunLimit(previousRuns))
        // Too few runs to keep each under 25% of an Upper week: a Daniels plan of them stays under the band, or holds at
        // a current volume already in it ([DanielsBands]).
        if (!danielsBands || spec.runsPerWeek >= DanielsBands.UPPER_SHARE_MIN_RUNS) return target
        return minOf(target, maxOf(DanielsBands.UPPER_FROM_M - unit, spec.currentVolume))
    }

    /**
     * The most full week [fullWeek] may land at after [previous], the full week before it as built without down weeks, so
     * a week after a down week rises from the week the down week replaced: [ProgressionRule.riseCap] of its volume (DOMAIN
     * "Weekly build-rise cap"). It bounds the week rather than lowering its target, so a week whose capped runs take
     * volume is raised toward its level as far as the cap allows ([raised]). Unbounded for full week 1, which rises from
     * no full week; for a week regaining established volume (AC 49), holding or following a held day (time away, a
     * limited day or a return window), or following a week the spike guard held after one; and for a plan that does not
     * build, a Maintenance plan's flat weeks or a Post-race plan's recovery.
     */
    private fun riseCap(
        fullWeek: Int,
        previous: Week?,
    ): Double {
        if (!ProgressionRule.riseCapping || previous == null) return Double.POSITIVE_INFINITY
        if (spec.goal.type != PlanType.RACE && spec.goal.type != PlanType.BASE) return Double.POSITIVE_INFINITY
        val index = spec.weekIndex(fullWeek)
        if (index in heldWeeks || previous.index in heldWeeks || previous.index in spikeHeldWeeks) return Double.POSITIVE_INFINITY
        if (ProgressionRule.regaining(levels[fullWeek - 2], spec.basis.regainVolume)) return Double.POSITIVE_INFINITY
        // Float headroom, so a week whose target is exactly the cap is built at its target.
        return ProgressionRule.riseCap(previous.volume) + VolumeMath.VOLUME_EPSILON
    }

    /**
     * The runs completed before the plan that the spike guard compares a run with ([RunSpikeGuard]), in the plan's unit:
     * the request's recent runs and, in a distance plan, a Post-race plan's race.
     */
    private val completedRuns: List<RunVolume> =
        spec.basis.recentRuns +
            listOfNotNull(
                (spec.goal as? PlanGoal.PostRace)
                    ?.race
                    ?.takeIf { volumeUnit == VolumeUnit.DISTANCE_M }
                    ?.let { RunVolume(it.raceDate, it.raceDistanceM) },
            )

    /** The spike guard's limit on the first of [drafts] over it after [completedRuns]; null when every one keeps it. */
    fun firstSpike(drafts: List<Draft>): Double? = RunSpikeGuard.firstOver(dated(drafts), completedRuns)

    /** [completedRuns] and the dated runs of [weeks], every week before the one the guard is read for. */
    private fun runsBefore(weeks: List<Week>): List<RunVolume> = completedRuns + weeks.flatMap { dated(it.workouts) }

    /** [drafts] as the spike guard reads them: every run but a race, by date. */
    private fun dated(drafts: List<Draft>): List<RunVolume> =
        drafts.filter { it.kind != WorkoutKind.RACE }.map { RunVolume(it.date, it.volume) }

    /**
     * The spike guard's limit on the first day week [index] may run on after [history], the runs dated before the week
     * ([RunSpikeGuard]): 1.3 times the longest run in the 30 days before it, null when none is. No run of the week
     * precedes that day, so a run there is held to it whatever the week holds; a later day's reference counts the week's
     * own earlier runs too, which a limit read from [history] alone would leave out, so those days are left to the runs
     * [guarded] finds over the guard.
     */
    private fun spikeCap(
        index: Int,
        history: List<RunVolume>,
    ): Double? =
        (schedule.runDays + schedule.raceWeekEasyDays)
            .map { dateIn(index, it) }
            .filter { it >= spec.startDate }
            .minOrNull()
            ?.let { RunSpikeGuard.limit(it, history) }

    /**
     * Week [index] as [build] builds it under a per-run limit (SPEC AC 56): under [stepLimit], the progression's own
     * limit (null: none), when every run then keeps the spike guard after [history], the runs dated before the week, and
     * the week's runs before it; a week whose runs keep the guard is built exactly as without it. Else the guard is folded
     * into the limit, the stricter of the two: built again under the lesser of the limit, a unit under the limit before,
     * and the limit of its first run over the guard, and under the week's [spikeCap] too when a run can keep it, while a
     * run is still over the guard. Each rebuild lowers the limit by at least a rounding unit, so the rebuilds end, at a
     * week whose runs all keep the guard or when the run over it is held under the method minimum, which no run can
     * keep: that week is left over the guard, and the plan does not fit ([fits]).
     */
    private fun guarded(
        index: Int,
        history: List<RunVolume>,
        stepLimit: Double?,
        build: (limit: Double?) -> Week,
    ): Week {
        guardLowered = false
        var week = build(stepLimit)
        if (!guarding) return week
        var units = stepLimit?.let(::wholeUnits)
        while (true) {
            val over = RunSpikeGuard.firstOver(dated(week.workouts), history) ?: return week
            val bound = listOfNotNull(units?.minus(1), wholeUnits(over)).min()
            if (bound < shakeoutUnits) return week
            val cap = spikeCap(index, history)?.let(::wholeUnits)?.takeIf { it >= shakeoutUnits }
            val lowered = cap?.let { minOf(bound, it) } ?: bound
            units = lowered
            guardLowered = true
            week = build(lowered * unit)
        }
    }

    /**
     * The [leadIn] week, if any, then full weeks 1..B at their [target]s, so week B peaks (SPEC AC 51, 53), then, in a
     * plan with a race, the weeks of its [taper] at their shares of that peak (AC 55), each also a unit under the week before.
     * Every full week's runs keep [perRunLimit] of the full weeks before it, and the spike guard ([guarded]) of every run
     * dated before it: the runs completed before the plan, the lead-in's and the earlier weeks', down weeks as placed. A
     * week the guard holds under its target is built to the most it holds under that limit instead ([next]). Build weeks
     * whose rounding lands them above what the plan's shape lets them be ([aboveShape]) are built again under it, in
     * another pass from week 1, until none is: every later week is then guarded by the runs the weeks before it end with
     * (AC 56), and V_pre reads the weeks as they end (AC 35). Each of the [DownWeeks.eligible] weeks, sized from the week
     * before it, replaces its week; one too small for a down week stays as built, its flag false (AC 96, 97). The
     * progression's per-run limit of every later week is read from the weeks as built without down weeks, the week a down
     * week replaced included, so every other week is exactly as with down weeks Off (SPEC AC 95, 99), but for the spike
     * guard, which reads the runs as dated. Each week is built, and the peak and taper sized, before its away days
     * [scaled] it (AC 29, 44). A Base plan ends at its last build week (AC 111); a Maintenance plan's build weeks hold at
     * its flat level (AC 118, 119).
     *
     * The passes end: a week's bound only ever falls (each pass keeps the lower of its bound and what [aboveShape] asks),
     * and a pass runs again only when it bounds another week or lowers a bound. Each bound is the volume of a week built
     * for this plan, a sum of runs each made of whole rounding units and the method's fixed steps (a session's warm-up,
     * reps and jogs), so the volumes under the first bound a week takes are finitely many: no bound falls forever, and
     * only the B full weeks can be bounded.
     *
     * The lead-in is sized from full week 1 ([leadIn]), whose spike guard reads the lead-in's runs: it is sized first
     * from week 1 as built without it, the passes read it, and when week 1 as they built it sizes a different lead-in, the
     * passes run once more reading that one, which the plan keeps.
     */
    private fun progressionWeeks(): List<Week> {
        // The run volumes of every full week before the one being built, as built without down weeks (AC 56, 95).
        val runs = mutableListOf<Double>()
        // The runs dated before the week being built as the plan would hold them without time away or down weeks, which
        // guard each week as built before its away days scale it, so that week is the same as in such a plan.
        val planned = mutableListOf<RunVolume>()
        // The runs dated before the week being built as the plan holds them, which guard each week as it is run.
        val history = mutableListOf<RunVolume>()

        // Week [index] under [limit] at [target], landing at most [bound], before its away days scale it. A week whose
        // capped runs take volume (AC 53) lands short of the target it is built at by what they take, so one built under
        // a [bound] below its target has the target raised by what it fell short, never past [target], while it still
        // lands under [bound]: the caps take their part once (AC 50, 53, 55, 182). The raised week's volume only grows,
        // by whole units, while it stays under [bound].
        fun raised(
            index: Int,
            target: Double,
            bound: Double,
            limit: Double?,
        ): Week {
            var t = minOf(target, bound)
            var built = weekUnder(index, t, limit)
            while (built.workouts.any(::isCapped) && bound - built.volume > roundingLoss && t < target) {
                t = minOf(target, t + bound - built.volume)
                val raised = weekUnder(index, t, limit)
                if (raised.volume > bound + VolumeMath.VOLUME_EPSILON || raised.volume <= built.volume + VolumeMath.VOLUME_EPSILON) break
                built = raised
            }
            return built
        }

        // Week [index] at [target], landing at most [bound], under [perRunLimit] and the spike guard ([guarded]): first as
        // built before its away days scale it, guarded by [planned], then as its away days scale it, guarded by
        // [history]. Under a stricter limit the guard folds in, the week's target is what its runs can reach, each at
        // that limit in whole units, as [target] reads the per-run limit, so the week is built for a volume it can hold
        // rather than lowered from one it cannot; a build week ([band]) reads its Daniels band from that target.
        fun next(
            index: Int,
            target: Double,
            bound: Double = target,
            band: Boolean = false,
        ): Week {
            val step = perRunLimit(runs)
            val unscaled =
                guarded(index, planned, step) { limit ->
                    val reachable = if (limit == step) target else minOf(target, reachable(checkNotNull(limit)))
                    if (band) bandVolumes[index] = reachable
                    raised(index, reachable, bound, limit)
                }
            val built = guarded(index, history, unscaled.runLimit) { scaled(unscaled, it) }
            if (guardLowered && index !in heldWeeks) spikeHeldWeeks += index
            runs += built.workouts.map { it.volume }
            planned += dated(unscaled.workouts)
            builtVolumes[index] = built.volume
            built.workouts.maxOfOrNull { it.volume }?.let { builtLongestRuns[index] = it }
            return built
        }

        // Full weeks 1..B after [leadIn], each week in [under] at most its volume there, each placed down week built in
        // its week's place; a pass replaces the figures the last one left.
        fun buildWeeks(
            under: Map<Int, Double>,
            leadIn: Week?,
        ): Pair<List<Week>, List<Week>> {
            runs.clear()
            builtVolumes.clear()
            builtLongestRuns.clear()
            planned.clear()
            planned += runsBefore(listOfNotNull(leadIn?.unscaled))
            history.clear()
            history += runsBefore(listOfNotNull(leadIn))
            spikeHeldWeeks.clear()
            val candidates = DownWeeks.eligible(spec, heldWeeks).toSet()
            val build = mutableListOf<Week>()
            val ramp = mutableListOf<Week>()
            for (fullWeek in 1..spec.buildWeeks) {
                val index = spec.weekIndex(fullWeek)
                val target = target(fullWeek, runs)
                bandVolumes[index] = target
                val bound = minOf(under[index] ?: Double.POSITIVE_INFINITY, riseCap(fullWeek, build.lastOrNull()))
                val week = next(index, target, bound, band = true)
                // A candidate is never full week 1, so its week before is in build.
                val size =
                    build.lastOrNull()?.takeIf { fullWeek in candidates }?.let { before ->
                        DownWeeks.size(
                            before.volume,
                            before.workouts.firstOrNull { it.kind == WorkoutKind.LONG }?.volume,
                            unit,
                            shakeoutUnits,
                        )
                    }
                val placed = size?.let { guarded(index, history, week.runLimit) { limit -> downWeek(index, limit, it) } } ?: week
                if (size != null && guardLowered) spikeHeldWeeks += index
                build += week
                ramp += placed
                history += dated(placed.workouts)
            }
            return build to ramp
        }

        // The passes over full weeks 1..B after [leadIn], ending as the class comment says; the weeks as built, with and
        // without down weeks, and the bound each week ended under.
        fun passes(
            leadIn: Week?,
            seed: Map<Int, Double>,
        ): Triple<List<Week>, List<Week>, Map<Int, Double>> {
            var under = seed
            var built = buildWeeks(under, leadIn)
            while (true) {
                val lowered = under + aboveShape(built.first).mapValues { (index, bound) -> minOf(bound, under[index] ?: bound) }
                // A week whose sessions alone pass its cap cannot come under it, and keeps the last pass.
                if (lowered == under) break
                under = lowered
                built = buildWeeks(under, leadIn)
            }
            return Triple(built.first, built.second, under)
        }

        // The lead-in after full week 1 under [bound] as the progression alone builds it: a week 1 the spike guard holds
        // short, by the lead-in's own runs among others, does not shrink the lead-in it is sized from.
        fun leadInUnder(bound: Double?): Week? {
            if (spec.leadInWeeks == 0) return null
            val index = spec.weekIndex(1)
            val band = bandVolumes[index]
            bandVolumes[index] = target(1, emptyList())
            return leadIn(raised(index, target(1, emptyList()), bound ?: Double.POSITIVE_INFINITY, perRunLimit(emptyList())))
                .also { band?.let { bandVolumes[index] = it } }
        }

        // The lead-in and full weeks, each week under [seed] at most; the lead-in sized again as the class comment says.
        fun settled(seed: Map<Int, Double>): Pair<Week?, Triple<List<Week>, List<Week>, Map<Int, Double>>> {
            var leadIn = leadInUnder(null)
            var settled = passes(leadIn, seed)
            val resized = leadInUnder(settled.third[spec.weekIndex(1)])
            if (resized != null && resized.workouts != leadIn?.workouts) {
                leadIn = resized
                settled = passes(leadIn, seed)
            }
            return leadIn to settled
        }
        // With the guard, the shape's bounds are first settled without it, and the guarded passes start from them: a
        // plan whose runs, so built, all keep the guard is then built exactly as without it, though an earlier pass
        // without the guard may have put a run over it.
        val seed =
            if (spikeGuard) {
                guarding = false
                settled(emptyMap()).second.third.also { guarding = true }
            } else {
                emptyMap()
            }
        val (leadIn, weeks) = settled(seed)
        val (build, ramp) = weeks
        if (!spec.goal.type.hasRace) return listOfNotNull(leadIn) + ramp
        val peak = build.last()
        planned.clear()
        planned += runsBefore(listOfNotNull(leadIn?.unscaled) + build.map { it.unscaled })
        history.clear()
        history += runsBefore(listOfNotNull(leadIn) + ramp)
        val taperWeeks =
            taper.weekShares
                .runningFold(peak) { previous, share ->
                    bandVolumes[previous.index + 1] = bandVolumes.getValue(peak.index)
                    next(previous.index + 1, spec.volumeCeiling, minOf(share * peak.unscaled.volume, previous.unscaled.volume - unit))
                        .also { history += dated(it.workouts) }
                }.drop(1)
        return listOfNotNull(leadIn) + ramp + taperWeeks
    }

    /**
     * The weeks of [build], full weeks 1..B as a pass built them, above what the plan's volume shape lets them be, each
     * with the volume it may take, each read as built before its away days scaled it (AC 29): in a race plan every week
     * above the peak, week B (SPEC AC 53, 182); in a Base plan every week above the least week after it, so its weeks
     * never fall and the last is the largest, those holding no away, limited or return-window day among them (AC 112);
     * none in a Maintenance plan, held at its flat target (AC 119), or a Post-race plan, which builds no week.
     */
    private fun aboveShape(build: List<Week>): Map<Int, Double> =
        when (spec.goal.type) {
            PlanType.RACE -> {
                val peak = build.last().unscaled.volume
                build.dropLast(1).filter { it.unscaled.volume > peak }.associate { it.index to peak }
            }
            PlanType.BASE ->
                build
                    .dropLast(1)
                    .mapIndexedNotNull { i, week ->
                        val least = build.drop(i + 1).minOf { it.unscaled.volume }
                        (week.index to least).takeIf { week.unscaled.volume > least }
                    }.toMap()
            PlanType.MAINTENANCE, PlanType.POST_RACE -> emptyMap()
        }

    /** Week [index]'s [days] around time away and limited days ([HeldDays.held]). */
    private fun held(
        index: Int,
        days: List<DayOfWeek> = schedule.runDays,
    ): Held = heldDays.held(index, days, ::dateIn)

    /**
     * Full week [index]'s roles at [target]: [fullWeekRoles] unless an away day or a dated hold is among its run days,
     * else [rolesAround] them. A [target] too small for a long run and an easy run at the method minimum has no long run
     * or session, so the week keeps one easy run when one reaches the minimum, else none, as a week left one run day
     * does (AC 40).
     */
    private fun rolesFor(
        index: Int,
        target: Double,
    ): Roles {
        val held = held(index)
        if (!held.dated) return fullWeekRoles
        if (wholeUnits(target) < MIN_NON_QUALITY_RUNS * shakeoutUnits) {
            return Roles(long = null, quality = emptyList(), held = held)
        }
        return rolesAround(held)
    }

    /**
     * A week's roles around its [held] run days (SPEC AC 40-42, 50): no run on a skipped day, and held days capped; the
     * long run on the nearest run day of the week not blocked when its own is, the earlier winning a tie, and none with
     * fewer than two run days left; as many of the schedule's sessions as the method allows the run days left and as
     * leave the long run an easy run, on the other days not blocked, spaced as the schedule spaces them.
     */
    private fun rolesAround(held: Held): Roles {
        val runDays = schedule.runDays - held.skip
        val open = runDays - held.blocked
        val long =
            open
                .minWithOrNull(compareBy({ abs(it.ordinal - spec.longRunDay.ordinal) }, { it.ordinal }))
                ?.takeIf { runDays.size >= MIN_NON_QUALITY_RUNS }
        val quality = qualityOn(open - setOfNotNull(long), runDays.size, long)
        return Roles(long, quality, held = held)
    }

    /**
     * As many of the schedule's sessions as the method allows a week of [runs] run days and as leave its [long] run an
     * easy run, on [candidates], spaced as the schedule spaces them (SPEC AC 42).
     */
    private fun qualityOn(
        candidates: List<DayOfWeek>,
        runs: Int,
        long: DayOfWeek?,
    ): List<DayOfWeek> {
        val count =
            minOf(schedule.qualityDays.size, spec.method.maxQualitySessionsPerWeek(runs), runs - MIN_NON_QUALITY_RUNS, candidates.size)
        return pickSpaced(candidates, count.coerceAtLeast(0), setOfNotNull(long))
    }

    /**
     * What [unscaled], a full week built as if it had no away day, keeps of its volume: n − k of n with k of its n run
     * days away (AC 29). A held day counts as available, so only its cap takes volume (AC 53).
     */
    private fun scaledTarget(unscaled: Week): Double = HeldDays.kept(unscaled.volume, schedule.runDays.size, held(unscaled.index).away.size)

    /**
     * [unscaled], a full week built as if it had no away or held day, with its away run days dropped and its held ones
     * capped: rebuilt at its [scaledTarget] under the same per-run guard (SPEC AC 29, 39, 53), or a stricter [runLimit],
     * on [rolesFor] its days. [unscaled] itself when none of its run days is away or held, but for a stricter [runLimit]:
     * the spike guard of a week whose earlier runs time away or a down week shortened ([guarded]), under which it is
     * built again on its own days, at most its volume.
     */
    private fun scaled(
        unscaled: Week,
        runLimit: Double? = unscaled.runLimit,
    ): Week {
        if (!held(unscaled.index).dated) {
            if (runLimit == unscaled.runLimit) return unscaled
            val built = weekUnder(unscaled.index, unscaled.volume, runLimit)
            return Week(built.index, built.workouts, built.qualityDays, built.runLimit, beforeAway = unscaled)
        }
        val target = scaledTarget(unscaled)
        val roles = rolesFor(unscaled.index, target)
        val built = keepingMinimum(roles) { weekUnder(unscaled.index, target, runLimit, it) }
        return Week(built.index, built.workouts, built.qualityDays, built.runLimit, beforeAway = unscaled)
    }

    /**
     * A held week [build]s on [roles], every run kept at the method minimum: no ceiling the validator checks reaches a
     * held week (SPEC AC 48), so one whose long run, sessions and easy runs cannot all keep it drops them as a week left
     * few run days does, keeping as many easy runs as reach the minimum, possibly none (AC 40).
     */
    private fun keepingMinimum(
        roles: Roles,
        build: (Roles) -> Week,
    ): Week = build(roles).takeIf { keepsMinimum(it.workouts) } ?: build(roles.copy(long = null, quality = emptyList()))

    /**
     * Week [index] as close under [bound] as rounding allows: the largest of the weeks built for [bound] and for up to
     * [roundingLoss] above it that lands at or under [bound], one whose runs all keep the method minimum first, else
     * the week built for [bound]. A week built for [bound] alone may land nearly [roundingLoss] short, and a week rebuilt
     * under a peak that is itself short would then miss its target by more than a unit (SPEC AC 44, 55); its whole
     * units can also fall a unit short of two runs at the minimum where [bound] plus a unit holds them (AC 48).
     */
    private fun weekUnder(
        index: Int,
        bound: Double,
        runLimit: Double?,
        roles: Roles = fullWeekRoles,
    ): Week {
        val candidates = (0..ProgressionRule.ROUNDING_LOSS_UNITS).map { week(index, bound + it * unit, roles, runLimit) }
        return candidates.filter { it.volume <= bound }.maxWithOrNull(compareBy({ keepsMinimum(it.workouts) }, { it.volume }))
            ?: candidates.first()
    }

    /**
     * Week [index] as a down week of [size] (SPEC AC 91–99): easy running under the week's per-run guard [runLimit], no
     * session, its long run capped at [DownWeekSize.longCapUnits].
     */
    private fun downWeek(
        index: Int,
        runLimit: Double?,
        size: DownWeekSize,
    ): Week {
        val roles = rolesFor(index, size.target).copy(quality = emptyList(), longCap = size.longCapUnits)
        val built = weekUnder(index, size.target, runLimit, roles)
        return Week(built.index, built.workouts, built.qualityDays, built.runLimit, downWeek = true)
    }

    /**
     * Week 0 when the plan starts after its folder Monday, else null: easy runs on the schedule's run days from the
     * start date on, a long run only when its day is one of them, no quality session, and full week 1's starting
     * volume prorated by its runs (SPEC AC 132-134), as rule 1 prorates it. A lead-in whose runs cannot all keep the
     * method minimum keeps fewer, and its volume is prorated again by the runs it keeps, until they all do. Each pass
     * floors its volume a hair under the exact value, so a lead-in whose runs' share of full week 1 is exactly the
     * minimum (5 mi over 5 runs) would lose a unit a pass and keep nothing: one that keeps nothing is prorated again in
     * whole units, float error aside, and so keeps at least one run whenever one run's share of full week 1 reaches the
     * minimum. Below that it keeps none: rule 1 holds a lead-in to that share per run it keeps. A lead-in is no build
     * week (AC 144), so its runs leave the full weeks' per-run cap alone and every full week is the same whatever the
     * start weekday (AC 135). Its week's [Held] then drops a run on an away day and holds one on a held day ([heldRun]),
     * leaving every other run as built (AC 212): built on the held roles, the lead-in would share its volume out anew.
     * When [week1], full week 1 as built before its away days, lands more than the rounding loss under its target (its
     * limited weekdays' caps hold it under the long-run share), its volume stands for the target, so the lead-in stays
     * under every full week (AC 182). Its runs keep the per-run guard of no earlier plan week and the spike guard of the
     * runs completed before the plan ([guarded]).
     */
    private fun leadIn(week1: Week): Week? {
        if (spec.leadInWeeks == 0) return null
        return guarded(0, completedRuns, perRunLimit(emptyList())) { leadIn(week1, it) }
    }

    /** The lead-in [leadIn] describes, every run within [limit]. */
    private fun leadIn(
        week1: Week,
        limit: Double?,
    ): Week {
        val roles =
            Roles(
                spec.longRunDay.takeIf { started(0, it) },
                quality = emptyList(),
                runCap = wholeUnits(checkNotNull(limit)),
            )
        val week1Target = target(1, emptyList()).let { if (week1.unscaled.volume < it - roundingLoss) week1.unscaled.volume else it }
        val prorated = { runs: Int -> week1Target * runs / spec.runsPerWeek }
        val week =
            leadInKeeping(roles, prorated).takeIf { it.workouts.isNotEmpty() }
                ?: leadInKeeping(roles) { runs -> (wholeUnits(prorated(runs)) + HALF_UNIT) * unit }
        val held = held(week.index)
        val kept = week.workouts.mapNotNull { heldRun(it, held) }
        return Week(week.index, kept, week.qualityDays, week.runLimit, beforeAway = week.takeIf { kept != it.workouts })
    }

    /**
     * [draft] as its week's [held] keeps it: none on a skipped day, one easy run of its volume within its cap on another
     * held day, none under the method minimum; else [draft].
     */
    private fun heldRun(
        draft: Draft,
        held: Held,
    ): Draft? {
        val day = draft.date.dayOfWeek
        if (day in held.skip) return null
        if (day !in held.blocked) return draft
        val units = minOf(wholeUnits(draft.volume), held.caps[day] ?: Int.MAX_VALUE)
        return if (units < shakeoutUnits) null else easyRun(draft.date, units)
    }

    /** The lead-in built for [volume] of the runs it keeps, from every started run day down until all it keeps fit. */
    private fun leadInKeeping(
        roles: Roles,
        volume: (Int) -> Double,
    ): Week {
        var runs = schedule.runDays.count { started(0, it) }
        while (true) {
            val week = week(0, volume(runs), roles)
            if (week.workouts.size >= runs) return week
            runs = week.workouts.size
        }
    }

    /** Whether [day] of week [weekIndex] falls on or after the plan's start date; only the lead-in has days before it. */
    private fun started(
        weekIndex: Int,
        day: DayOfWeek,
    ): Boolean = dateIn(weekIndex, day) >= spec.startDate

    /** Whole units in [volume], such as a run limit, an exact multiple kept whole ([VolumeMath.wholeUnits]). */
    private fun wholeUnits(volume: Double): Int = VolumeMath.wholeUnits(volume, unit)

    /** Whole units strictly inside [volume], an exact multiple giving one fewer ([VolumeMath.floorUnits]). */
    private fun floorUnits(volume: Double): Int = VolumeMath.floorUnits(volume, unit)

    /**
     * A normal training week's easy run in whole units: [week]'s longest, the method minimum when it has none. A Copeland
     * race week (Tables 3.3 and 3.5) runs its easy runs at this length, the last ones cut, and none longer.
     */
    fun normalEasyUnits(week: Week): Int =
        week.workouts.filter { it.kind == WorkoutKind.EASY && !it.session }.maxOfOrNull { wholeUnits(it.volume) } ?: shakeoutUnits

    /**
     * The plan's weeks: a race plan's training weeks, the taper applied to the last of them, then race week
     * ([raceLayout]); a Base plan's, its easy runs carrying its hill sprints ([withHillSprints]); a Maintenance plan's;
     * a Post-race plan's [recoveryWeeks].
     */
    fun layout(): Layout =
        when (val goal = spec.goal) {
            is PlanGoal.Race -> raceLayout(progressionWeeks(), goal)
            is PlanGoal.Base -> Layout(this, withHillSprints(progressionWeeks()), emptyList())
            PlanGoal.Maintenance -> Layout(this, progressionWeeks(), emptyList())
            is PlanGoal.PostRace -> Layout(this, recoveryWeeks(goal.race), emptyList())
        }

    /**
     * A race plan's training [weeks], the taper applied to the last of them, then race week with the race [goal]: its
     * runs before the race as the taper's [RaceWeekShape] plans them ([RaceWeek]), sessions and easy runs alike within
     * the method's bound and budget ([MethodPlanBuilder.raceWeekBudget]: a share of the peak less the race, AC 55, or a
     * Copeland week's normal week less its cuts) and the ceiling with the race where the race counts toward it. A race
     * week its time away or limited days hold is easy only, at what that race week keeps of the one planned without them.
     */
    private fun raceLayout(
        weeks: List<Week>,
        goal: PlanGoal.Race,
    ): Layout {
        val raceDate = goal.date
        val tapered =
            guarded(weeks.last().index, runsBefore(weeks.dropLast(1)), weeks.last().runLimit) { taper(weeks.last(), raceDate, it) }
        if (guardLowered && tapered.index !in heldWeeks) spikeHeldWeeks += tapered.index
        val training = weeks.dropLast(1) + tapered
        val last = training.last()
        builtVolumes[last.index] = last.volume
        val raceBand = spec.method.raceBand(spec.anchorVdot, goal.distanceM)
        val raceStep = LeafStep(StepLabels.RACE, null, goal.distanceM, DistanceUnit.KM, raceBand, StepIntensity.INTERVAL)
        val race = draft(raceDate, WorkoutKind.RACE, listOf(raceStep), null)
        val peak = weeks[spec.peakWeekIndex].unscaled
        val counted = if (ProgressionRule.raceLeftOutOfVolume(race.volume, spec.currentVolume)) 0.0 else race.volume
        val bound = minOf(builder.raceWeekBound(this, peak.volume, last.volume, race.volume), spec.volumeCeiling - counted)
        // The method's budget: a share of the peak less the race, or a Copeland week's own normal week less its cuts.
        val raceWeekBudget = minOf(bound, builder.raceWeekBudget(this, peak, race.volume)).coerceAtLeast(0.0)
        // No run longer than a Copeland week's normal easy run, or else than the last week's longest easy run (its longest
        // run when it has none), so race week reaches its budget (AC 55) without lengthening one.
        // A session run easy is still the session's day, not an easy run's ([MethodPlanBuilder.asEasy]).
        val lastEasy = last.workouts.filter { it.kind == WorkoutKind.EASY && !it.session }.ifEmpty { last.workouts }
        val shapeCap =
            if (taper.raceWeek.easyCuts != null) normalEasyUnits(peak) else wholeUnits(lastEasy.maxOfOrNull { it.volume } ?: 0.0)
        val shareTrim = longRunShareExceeded(last.workouts)
        val days = schedule.raceWeekEasyDays
        // Its away days drop their runs and scale the rest, and its held days cap theirs, as a training week's do; the
        // race is exempt (AC 29, 50, 208, 209).
        val held = held(training.size, days)
        // Race week under the spike guard of every run before it ([guarded]): every run, the kept long run included,
        // within the guard's cap when the week as planned passes it.
        val history = runsBefore(training)
        val raceWeek =
            guarded(training.size, history, null) { limit ->
                val runCap = limit?.let { minOf(shapeCap, wholeUnits(it)) } ?: shapeCap
                val planned =
                    RaceWeek(training.size, raceDate, raceBand, peak, bound, raceWeekBudget, runCap, race.volume, shareTrim, limit)
                        .runs()
                val runs =
                    if (held.blocked.isEmpty()) {
                        planned
                    } else {
                        raceWeekEasyRuns(
                            training.size,
                            runCap,
                            shareTrim,
                            race.volume,
                            HeldDays.kept(planned.sumOf { it.volume }, days.size, held.away.size),
                            held,
                        )
                    }
                Week(training.size, runs, emptyList(), limit)
            }.workouts
        return Layout(this, training, raceWeek + race)
    }

    /**
     * Race week [index]'s easy days sharing [budget] as a training week's do, around its [held] days: as many as keep the
     * method minimum each, none past [runCap], within the long-run share beside the race of [raceVolume] when [shareTrim].
     */
    private fun raceWeekEasyRuns(
        index: Int,
        runCap: Int,
        shareTrim: Boolean,
        raceVolume: Double,
        budget: Double,
        held: Held,
    ): List<Draft> {
        val days = schedule.raceWeekEasyDays - held.skip
        val roles = Roles(long = null, quality = emptyList(), runCap = runCap, raceWeekDays = days, held = held)
        val runs = shape(index, budget, budget, roles, limitUnits = null, shakeoutVolume = 0.0).easy
        return (if (shareTrim) withinShare(runs, raceVolume) else runs).map { (day, units) -> easyRun(dateIn(index, day), units) }
    }

    /**
     * Race week [index]'s runs before the race on [raceDate], as the taper's [RaceWeekShape] plans them on the schedule's
     * race-week days: its sharpener, with its last reps at [raceBand], then its sessions, then easy runs, all within
     * [budget]. A shape with [RaceWeekShape.easyCuts] gives each easy run the [peak] week's normal easy run less its
     * cut ([normalEasyUnits]), its sessions sized as the peak week's, while all of it fits; otherwise, and for a shape
     * without them, the sessions are sized for [budget] and the easy days share what they leave. A budget that holds no
     * run leaves race week shakeouts at the method minimum on its days nearest the race, as many as [bound] holds. Every
     * run keeps [runCap], sessions included: a session is shortened to it, or dropped when not one rep fits, its day then
     * easy, and a sharpener longer is dropped; with [shareTrim], race week's easy runs keep the long-run share of the
     * week, its sessions and race of [raceVolume] included ([withinShare]). A shape with [RaceWeekShape.longRunDaysBefore]
     * keeps the [peak] week's long run as it was built, on its day when that is far enough before the race ([keptLongRun]),
     * in place of a race-week day: its own, else the nearest; it and the race, then in a session's place, count against
     * [budget], and it keeps sessions off the days beside it, unless it is longer than [longLimit].
     */
    private inner class RaceWeek(
        val index: Int,
        val raceDate: LocalDate,
        val raceBand: PaceBand,
        val peak: Week,
        val bound: Double,
        val budget: Double,
        val runCap: Int,
        val raceVolume: Double,
        val shareTrim: Boolean,
        val longLimit: Double? = null,
    ) {
        private val planned = taper.raceWeek
        private val long = keptLongRun()
        private val days =
            schedule.raceWeekEasyDays.let { all ->
                val day = long?.date?.dayOfWeek ?: return@let all
                all - (if (day in all) day else all.minWith(compareBy({ abs(it.ordinal - day.ordinal) }, { it.ordinal })))
            }

        private fun daysBefore(day: DayOfWeek): Int = raceDate.dayOfWeek.ordinal - day.ordinal

        /**
         * The [peak] week's long run as it was built, on its weekday of race week when that is at least
         * [RaceWeekShape.longRunDaysBefore] days before the race; null without one, or for a day nearer the race or after
         * it, or a race week with no run before the race.
         */
        private fun keptLongRun(): Draft? {
            planned.longRunDaysBefore ?: return null
            val run = peak.workouts.firstOrNull { it.kind == WorkoutKind.LONG } ?: return null
            val day = run.date.dayOfWeek
            if (schedule.raceWeekEasyDays.isEmpty() || daysBefore(day) < HardDays.longRunWindow(spec.method, planned)) return null
            if (longLimit != null && run.volume > longLimit + VolumeMath.VOLUME_EPSILON) return null
            return draft(dateIn(index, day), WorkoutKind.LONG, run.steps, run.note)
        }

        fun runs(): List<Draft> {
            val sharpener =
                planned.sharpener
                    ?.let { s ->
                        val day = days.filter { daysBefore(it) in s.daysBefore }.maxByOrNull(::daysBefore) ?: return@let null
                        builder.sharpener(this@PlanContext, s, raceBand)?.let { session(day, it) }
                    }?.takeIf { it.volume <= minOf(budget, runCap * unit) + VolumeMath.VOLUME_EPSILON }
            val allowed = schedule.qualityDays.size
            val count = minOf(planned.sessions ?: (allowed - 1), allowed - if (sharpener == null) 0 else 1).coerceAtLeast(0)
            val sessionDays = mutableListOf<DayOfWeek>()
            val taken = listOfNotNull(sharpener?.date?.dayOfWeek, long?.date?.dayOfWeek)
            for (day in days.filter { it !in taken && daysBefore(it) >= spec.method.qualityMinDaysBeforeRace }.sortedBy(::daysBefore)) {
                if (sessionDays.size == count) break
                if ((taken + sessionDays).all { abs(it.ordinal - day.ordinal) > 1 }) sessionDays += day
            }
            val fixed = listOfNotNull(sharpener, long)
            val easyDays = days - taken.toSet() - sessionDays.toSet()
            // Keeping its long run, the week runs its race in a session's place, so the race counts against its budget.
            val left = budget - fixed.sumOf { it.volume } - (if (long == null) 0.0 else raceVolume)
            val rest =
                (planned.easyCuts?.let { normalWeek(it, sessionDays.sorted(), easyDays, left) })
                    ?: sharedWeek(sessionDays.sorted(), easyDays, left)
            return (fixed + rest).sortedBy { it.date }.ifEmpty { shakeouts() }
        }

        /**
         * Race week's days nearest the race each holding a shakeout at the method minimum, as many as [bound] holds,
         * none past [runCap]: race week when its budget holds no run.
         */
        private fun shakeouts(): List<Draft> {
            if (runCap < shakeoutUnits) return emptyList()
            val count = minOf(days.size, floorUnits(bound).coerceAtLeast(0) / shakeoutUnits)
            return trimmed(days.takeLast(count).map { it to shakeoutUnits }, emptyList()).map { (day, units) ->
                easyRun(dateIn(index, day), units)
            }
        }

        /**
         * [sessionDays]' sessions sized as the peak week's, shortened to [runCap] (none when not one rep fits, its day
         * then easy), and [easyDays]' runs the peak week's less [cuts]; null past [budget].
         */
        private fun normalWeek(
            cuts: List<Double>,
            sessionDays: List<DayOfWeek>,
            easyDays: List<DayOfWeek>,
            budget: Double,
        ): List<Draft>? {
            val sessions =
                if (sessionDays.isEmpty()) {
                    emptyList()
                } else {
                    sessionsWithin(index, schedule.qualityDays.size, peak.volume, runCap)?.take(sessionDays.size).orEmpty()
                }
            val normal = normalEasyUnits(peak)
            val easy =
                (easyDays + sessionDays.drop(sessions.size))
                    .sorted()
                    .reversed()
                    .mapIndexed { fromRace, day ->
                        val cut = cuts.getOrElse(fromRace) { 0.0 }
                        day to minOf(runCap, (normal * (1 - cut)).toInt()).coerceAtLeast(shakeoutUnits)
                    }.reversed()
            val drafts = sessionDays.take(sessions.size).zip(sessions, ::session)
            val trimmed = trimmed(easy, drafts)
            val runs = drafts + trimmed.map { (day, units) -> easyRun(dateIn(index, day), units) }
            return runs.takeIf { it.sumOf { d -> d.volume } <= budget + VolumeMath.VOLUME_EPSILON && trimmed.size == easy.size }
        }

        /**
         * [sessionDays]' sessions sized for [budget] and shortened to [runCap], fewer when they do not fit, and [easyDays]
         * sharing what they leave.
         */
        private fun sharedWeek(
            sessionDays: List<DayOfWeek>,
            easyDays: List<DayOfWeek>,
            budget: Double,
        ): List<Draft> {
            val target = budget.coerceAtLeast(0.0)
            val roles = Roles(long = null, quality = sessionDays, runCap = runCap, raceWeekDays = easyDays)
            // Sessions sized for more than the week keeps would pass their caps of it: sized again for what it keeps.
            var sessionTarget = target
            var runs: List<Draft>
            do {
                val built = shape(index, target, sessionTarget, roles, limitUnits = runCap, shakeoutVolume = 0.0)
                val drafts = built.qualityDays.zip(built.sessions, ::session)
                runs = drafts + trimmed(built.easy, drafts).map { (day, units) -> easyRun(dateIn(index, day), units) }
                val kept = runs.sumOf { it.volume }
                val sized = sessionTarget
                sessionTarget = minOf(sessionTarget, kept)
            } while (drafts.isNotEmpty() && kept < sized - roundingLoss)
            // Sessions the week cannot hold leave it easy.
            if (sessionDays.isNotEmpty() && runs.sumOf { it.volume } > target + VolumeMath.VOLUME_EPSILON) {
                return sharedWeek(emptyList(), (easyDays + sessionDays).sorted(), budget)
            }
            return runs
        }

        /** A quality session of [steps] on [day] of race week. */
        private fun session(
            day: DayOfWeek,
            steps: List<StepNode>,
        ): Draft = this@PlanContext.session(dateIn(index, day), steps)

        /** [easy] kept within the long-run share beside [sessions] and the race when [shareTrim] ([withinShare]). */
        private fun trimmed(
            easy: List<Pair<DayOfWeek, Int>>,
            sessions: List<Draft>,
        ): List<Pair<DayOfWeek, Int>> = if (shareTrim) withinShare(easy, raceVolume + sessions.sumOf { it.volume }) else easy
    }

    /**
     * A Post-race plan's weeks after [postRace] (SPEC AC 122–128). Recovery week r, days 7r − 6 to 7r after race day,
     * keeps its scheduled run days nearest its end, at most [PostRace.maxRuns]; each kept day from the start date on
     * that is no rest day holds one easy run of its [PostRace.share] of V_race, the plan's current volume, over the days
     * its week keeps, floored to the unit ([GradedReturn.cap]), within the per-run guard of the full weeks before it
     * (AC 56), and none under the method minimum. These runs are no long runs (AC 126), so no share shortens them. Away
     * days drop their runs and held days hold theirs, as in every plan (AC 49, [held]), and a full week with k of the n
     * days holding its recovery runs away keeps at most n − k of n of its volume without them ([HeldDays.kept], AC 29):
     * a rest day, a day past the recovery or one its week does not keep holds no run, so its being away takes nothing.
     * Daniels' strides ride on the last run of the last 7 recovery days that can carry them (AC 126).
     */
    private fun recoveryWeeks(postRace: RecoveryRace): List<Week> {
        val distance = postRace.raceDistanceM
        val raceDate = postRace.raceDate
        val formula =
            (1..PostRace.recoveryDays(distance) / DAYS_PER_WEEK)
                .flatMap { r ->
                    val scheduled =
                        (DAYS_PER_WEEK * (r - 1) + 1..DAYS_PER_WEEK * r)
                            .map { it to raceDate.plus(it, DateTimeUnit.DAY) }
                            .filter { (_, date) -> date.dayOfWeek in schedule.runDays }
                    val kept = scheduled.takeLast(PostRace.maxRuns(distance, r) ?: scheduled.size)
                    kept.mapNotNull { (day, date) ->
                        val share =
                            PostRace.share(distance, day)?.takeIf { date >= spec.startDate } ?: return@mapNotNull null
                        date to GradedReturn.cap(share, spec.currentVolume, kept.size, volumeUnit, spec.distanceUnit)
                    }
                }.toMap()
        val earlier = mutableListOf<Double>()
        val history = completedRuns.toMutableList()
        val weeks =
            (0 until spec.weeks).map { index ->
                val limit = wholeUnits(perRunLimit(earlier))
                val guarded =
                    formula
                        .filterKeys { weekIndexFrom(spec.folderStart, it) == index }
                        .map { (date, units) -> date to minOf(units, limit) }
                        .filter { it.second >= shakeoutUnits }
                // The week's own run days, without time away: a held day caps its run, one capped under the minimum holds none.
                val held = held(index, guarded.map { it.first.dayOfWeek })
                val unscaled =
                    guarded
                        .filterNot { (date, _) -> date.dayOfWeek in held.skip - held.away }
                        .map { (date, units) -> date to minOf(units, held.caps[date.dayOfWeek] ?: units) }
                val kept = unscaled.filterNot { (date, _) -> date.dayOfWeek in held.away }
                val full = index >= spec.leadInWeeks
                val runs =
                    if (!full || kept.size == unscaled.size) {
                        kept
                    } else {
                        scaledUnder(kept, HeldDays.kept(unscaled.sumOf { it.second }.toDouble(), unscaled.size, unscaled.size - kept.size))
                    }.let { if (spikeGuard) spikeGuarded(it, history) else it }
                history += runs.map { (date, units) -> RunVolume(date, units * unit) }
                if (full) {
                    earlier += runs.map { it.second * unit }
                    builtVolumes[index] = runs.sumOf { it.second } * unit
                }
                runs
            }
        val strides = builder.strides(bands)
        val stridesOn =
            strides?.let { step ->
                val lastWeek = postRace.lastRecoveryDay.minus(DAYS_PER_WEEK - 1, DateTimeUnit.DAY)
                weeks
                    .flatten()
                    .lastOrNull { (date, units) ->
                        date >= lastWeek && heldDays.hold(date)?.extra != false && units - unitsOf(step) >= shakeoutUnits
                    }?.first
            }
        return weeks.mapIndexed { index, runs ->
            Week(index, runs.map { (date, units) -> recoveryRun(date, units, strides.takeIf { date == stridesOn }) }, emptyList(), null)
        }
    }

    /**
     * [runs] (date, units, in date order) each shortened to the spike guard's limit after [history] and the runs before
     * it, floored to the unit, one then under the method minimum dropped.
     */
    private fun spikeGuarded(
        runs: List<Pair<LocalDate, Int>>,
        history: List<RunVolume>,
    ): List<Pair<LocalDate, Int>> {
        val seen = history.toMutableList()
        return runs.mapNotNull { (date, units) ->
            val kept = RunSpikeGuard.limit(date, seen)?.let { minOf(units, wholeUnits(it)) } ?: units
            (date to kept).takeIf { kept >= shakeoutUnits }?.also { seen += RunVolume(date, kept * unit) }
        }
    }

    /** A recovery run of [units] on [date], [strides] riding inside it when set. */
    private fun recoveryRun(
        date: LocalDate,
        units: Int,
        strides: StepNode?,
    ): Draft = strides?.let { easyWith(date, units, it) } ?: easyRun(date, units)

    /**
     * [runs] (date, units) each scaled by the same factor to total at most [bound], floored to the unit with an exact
     * multiple kept whole, any then under the method minimum dropped.
     */
    private fun scaledUnder(
        runs: List<Pair<LocalDate, Int>>,
        bound: Double,
    ): List<Pair<LocalDate, Int>> {
        val total = runs.sumOf { it.second }
        if (total <= bound) return runs
        return runs
            .map { (date, units) ->
                date to VolumeMath.wholeUnits(units * bound, total.toDouble())
            }.filter { it.second >= shakeoutUnits }
    }

    /**
     * Race week's [runs] (day, units, in weekday order) shortened, longest first, until the longest keeps the long-run
     * share of race week with the race's [raceVolume]: the taper week took AC 61's exception, so race week may not take
     * a second. A run that would drop under the method minimum is dropped instead, the one furthest from the race
     * first, so race week keeps the days nearest the race as its budget trim does.
     */
    private fun withinShare(
        runs: List<Pair<DayOfWeek, Int>>,
        raceVolume: Double,
    ): List<Pair<DayOfWeek, Int>> {
        val kept = runs.toMutableList()
        val share = spec.method.longRunMaxShare
        while (kept.isNotEmpty()) {
            val longest = kept.maxOf { it.second }
            if (longest * unit <= share * (kept.sumOf { it.second } * unit + raceVolume)) break
            if (longest > shakeoutUnits) {
                val i = kept.indexOfFirst { it.second == longest }
                kept[i] = kept[i].first to longest - 1
            } else {
                kept.removeAt(0)
            }
        }
        return kept
    }

    /** Whether [draft] is an easy or long run, not a session its method runs easy ([MethodPlanBuilder.asEasy]). */
    private fun easyOrLong(draft: Draft): Boolean = (draft.kind == WorkoutKind.EASY && !draft.session) || draft.kind == WorkoutKind.LONG

    /** Whether every easy and long run among [drafts] keeps the method minimum, any extra it carries aside. */
    private fun keepsMinimum(drafts: List<Draft>): Boolean =
        drafts
            .filter(::easyOrLong)
            .all { volumeOf(it.steps.take(1), volumeUnit) >= spec.method.easyRunMinimum - VolumeMath.VOLUME_EPSILON }

    /**
     * Whether a week's longest easy or long run passes the method's long-run share of the week (AC 61), its easy runs
     * held to a cap ([HeldDays.hold]) counted as runs fewer ([TrainingMethod.longRunPassesShare]), as the analysis
     * counts them ([PlanIntent.capsRun]).
     */
    private fun longRunShareExceeded(
        workouts: List<Draft>,
        upperShare: Boolean = true,
    ): Boolean {
        val longest = workouts.filter(::easyOrLong).maxOfOrNull { it.volume } ?: return false
        val volumes = workouts.map { it.volume }
        val capped = workouts.count(::isCapped)
        return !spec.method.longRunPassesShare(longest, volumes, capped) ||
            !DanielsBands.longRunKeepsCap(longest, volumes, capped, (maxRunUnits * unit).takeIf { danielsBands }, upperShare)
    }

    /**
     * Week [index] at about [target]: the long run, the method's sessions and easy runs sharing the rest, no easy
     * run longer than the long run, no run above the method's long-run share in a week of enough runs to be held to it
     * and, with a [runLimit], no run, session included, above it (SPEC AC 56). A target the week's runs cannot hold
     * under those caps is lowered until they can, so the week comes in under its target. Its shakeouts sit outside the
     * target. A held day keeps its capped run, and only the caps take volume: the week holds at its target less what
     * they took while its long run keeps the share, else it is lowered as above, its sessions and run days kept and no
     * other run lengthened past the share (SPEC AC 42, 50, 53). A week of 3 runs, one capped, is held by the share to
     * under the cap ÷ 0.3.
     */
    fun week(
        index: Int,
        target: Double,
        roles: Roles = fullWeekRoles,
        runLimit: Double? = null,
    ): Week {
        val limitUnits = runLimit?.let(::wholeUnits)
        val shakeouts =
            roles.shakeouts.map {
                draft(dateIn(index, it), WorkoutKind.EASY, listOf(builder.easy(shakeoutUnits, this)), builder.easyNote)
            }
        val shakeoutVolume = shakeouts.sumOf { it.volume }
        var t = target
        var kept: Week? = null
        // What an Upper week's cap holds it to, its sessions sized for that instead of its target.
        var upperSized: Double? = null
        while (true) {
            var sized = minOf(t, upperSized ?: t)
            var shape = shape(index, t, sized, roles, limitUnits, shakeoutVolume)
            // Its sessions are sized for what the week keeps once its caps take their part, so they keep their caps of it.
            while (t - shape.capped * unit < sized) {
                sized = t - shape.capped * unit
                shape = shape(index, t, sized, roles, limitUnits, shakeoutVolume)
            }
            // Lowered past what its runs can each hold at the method minimum, the week stays at the last target they could.
            if (!shape.holds) kept?.let { return it }
            val week = build(index, shape, shakeouts, runLimit, roles)
            val structured = week.volume - shakeoutVolume
            // Only the caps take volume (SPEC AC 53): a week short by what they took holds while its long run keeps the share.
            val held = shape.capped == 0 || roles.runCap != null || !longRunShareExceeded(week.workouts)
            if ((structured >= t - shape.capped * unit - roundingLoss && held) || t <= roundingLoss) return week
            // A Daniels cap holds the week under its target ([DanielsBands]): lowering the target would only lower the cap,
            // so the week keeps it, its sessions sized again for what it holds until they keep their caps of it.
            if (shape.capBound && shape.holds && held) {
                if (structured >= sized - roundingLoss || structured >= (upperSized ?: Double.POSITIVE_INFINITY)) return week
                upperSized = structured
                continue
            }
            if (shape.holds) kept = week
            t = floorUnits(structured) * unit
        }
    }

    /**
     * The runs of week [index] at exactly [target], in whole units, and the one place a week drops runs: the most
     * sessions, sized for [sessionTarget], that fit their caps, then the most easy runs, whose first shape keeps every run at the method minimum.
     * Easy runs drop first, the kept ones spread furthest from the week's other runs (race week: nearest the race);
     * then a session drops before a full week's long run loses its last easy run ([MIN_NON_QUALITY_RUNS]), and with no
     * session left the week is easy-only. A lead-in keeps whatever fits, its long run included, possibly nothing. When
     * no shape holds, the week with every run, which [fits] then rejects.
     */
    private fun shape(
        index: Int,
        target: Double,
        sessionTarget: Double,
        roles: Roles,
        limitUnits: Int?,
        shakeoutVolume: Double,
    ): Shape {
        val upper = upperWeek(index) && roles.runCap == null
        // No run of a Daniels week, session included, past its longest run ([DanielsBands]).
        val runLimitUnits = if (danielsBands) minOf(limitUnits ?: Int.MAX_VALUE, maxRunUnits) else limitUnits
        val shareCap =
            roles.runCap ?: floorUnits(spec.method.longRunMaxShare * (target + shakeoutVolume - roundingLoss)).coerceAtLeast(0)
        val longDays = setOfNotNull(roles.long)
        val minEasy = if (roles.long != null && spec.fullWeekOf(index) != null) MIN_NON_QUALITY_RUNS - 1 else 0
        // Every session count that fits its caps, most first; none leaves an easy-only week.
        val sessionCounts =
            (roles.quality.size downTo 1).asSequence().mapNotNull { sessionsWithin(index, it, sessionTarget, runLimitUnits) } +
                sequenceOf(emptyList())
        var first: Shape? = null
        for (sessions in sessionCounts) {
            val qualityDays = pickSpaced(roles.quality, sessions.size, longDays)
            val scheduled =
                roles.raceWeekDays
                    ?: (schedule.runDays - longDays - qualityDays.toSet() - roles.shakeouts.toSet() - roles.held.skip).filter {
                        started(index, it)
                    }
            val available = floorUnits(target - sessions.sumOf { volumeOf(it, volumeUnit) }).coerceAtLeast(0)
            for (easyCount in scheduled.size downTo minOf(minEasy, scheduled.size)) {
                val runs = longDays.size + sessions.size + easyCount + roles.shakeouts.size
                // A run cap stands in for the share; without one, a week of too few runs to be held to the share splits
                // evenly instead.
                val even = roles.runCap == null && !spec.method.longRunShareBinds(runs)
                // An Upper week of enough runs also holds its long run to the band's share of the week, rounded up when
                // runs held to it rounded down could not carry the week (within the tolerance rule 2 allows).
                val upperShare =
                    (DanielsBands.UPPER_LONG_RUN_SHARE * (target + shakeoutVolume))
                        .let { share ->
                            VolumeMath.wholeUnits(share, unit).let { whole ->
                                if (whole * runs < wholeUnits(target + shakeoutVolume)) VolumeMath.ceilUnits(share, unit) else whole
                            }
                        }.takeIf { upper && runs >= DanielsBands.UPPER_SHARE_MIN_RUNS }
                val cap = if (even) available else minOf(shareCap, upperShare ?: shareCap)
                val maxRun = runLimitUnits?.let { minOf(cap, it) } ?: cap
                // The long run grows past its share only as far as the easy runs need to stay under it.
                val divisor = easyCount + 1
                val grown = maxOf(floorUnits(LONG_RUN_SHARE * target), available / divisor + if (available % divisor == 0) 0 else 1)
                val longRun =
                    roles.long?.let {
                        it to
                            minOf(maxRun, roles.longCap ?: maxRun, if (even) available / (easyCount + 1) else grown)
                    }
                val long = longRun?.second
                val runCap = long ?: maxRun
                val easyDays =
                    roles.raceWeekDays?.takeLast(easyCount)
                        ?: pickSpaced(scheduled, easyCount, longDays + qualityDays + roles.shakeouts)
                val shares = distribute((available - (long ?: 0)).coerceAtLeast(0), easyCount).map { minOf(it, runCap) }
                // A held day's run takes no more than its cap (SPEC AC 33, 34, 50).
                val easyUnits = easyDays.zip(shares) { day, units -> minOf(units, roles.held.caps[day] ?: units) }
                val holds = (long == null || long >= shakeoutUnits) && easyUnits.all { it >= shakeoutUnits }
                if (!holds && first != null) continue
                // What capped easy runs cannot carry lengthens the sessions' warm-up and cool-down, each session still no
                // longer than the long run; the rest is left unplanned.
                val spare = available - (long ?: 0) - easyUnits.sum()
                val shape =
                    Shape(
                        sessions,
                        qualityDays,
                        longRun,
                        easyDays.zip(easyUnits),
                        spare,
                        runCap,
                        holds,
                        capped = shares.sum() - easyUnits.sum(),
                        capBound =
                            danielsBands && roles.runCap == null && long != null && long >= minOf(upperShare ?: maxRunUnits, maxRunUnits),
                    )
                if (holds) return shape
                first = shape
            }
        }
        // A lead-in whose long run cannot keep the minimum on its own keeps no run: no other run could be longer.
        if (minEasy == 0 && roles.long != null) return Shape(emptyList(), emptyList(), null, emptyList(), 0, 0, holds = true)
        return checkNotNull(first)
    }

    /**
     * Week [index] built from [shape] on [roles], with its [shakeouts]. The method's extra rides inside its run's share,
     * so a run with strides is no longer than any other easy run; a run that would fall under the method minimum beside
     * it goes without. A week its away days leave two run days or fewer is not held to the long-run share, so it
     * carries none: the extra would leave its easy run under the long run and fail the even split (AC 39). Nor is a week
     * whose capped held days leave it two uncapped run days or fewer, so only a capped run there carries one (AC 34,
     * 50), and its long run is no longer than its session ([evenSplitLong]).
     */
    private fun build(
        index: Int,
        shape: Shape,
        shakeouts: List<Draft>,
        runLimit: Double?,
        roles: Roles,
    ): Week {
        val runDays = schedule.runDays - roles.held.skip
        val extra = builder.extra(this, spec.fullWeekOf(index))?.takeIf { runDays.size > MIN_NON_QUALITY_RUNS }
        // A week split evenly between its uncapped runs: only a capped run carries it.
        val evenSplit = splitsEvenly(roles.held)
        val padded =
            shape.sessions.zip(distribute(shape.spare, shape.sessions.size)) { steps, units ->
                padded(steps, minOf(units, floorUnits(shape.runCap * unit - volumeOf(steps, volumeUnit)).coerceAtLeast(0)))
            }
        val others =
            shape.qualityDays.zip(padded) { day, steps -> session(dateIn(index, day), steps) } +
                shape.easy.map { (day, units) ->
                    val date = dateIn(index, day)
                    extra
                        ?.takeIf { it.first == day && day !in roles.held.plain && (!evenSplit || day in roles.held.caps) }
                        ?.let { easyWith(date, units, it.second) }
                        ?: easyRun(date, units)
                } + shakeouts
        val long =
            shape.long?.let { (day, units) ->
                draft(
                    dateIn(index, day),
                    WorkoutKind.LONG,
                    listOf(builder.easy(evenSplitLong(units, others, roles), this).copy(label = StepLabels.LONG)),
                    builder.easyNote,
                )
            }
        return Week(index, (listOfNotNull(long) + others).sortedBy { it.date }, shape.qualityDays, runLimit)
    }

    /** A quality session of [steps] on [date], or the easy run its method runs instead ([MethodPlanBuilder.asEasy]). */
    private fun session(
        date: LocalDate,
        steps: List<StepNode>,
    ): Draft {
        val easy = spec.fullWeekOf(daysBetweenLong(spec.folderStart, date).toInt() / DAYS_PER_WEEK)?.let { builder.asEasy(this, it, steps) }
        return if (easy ==
            null
        ) {
            draft(date, WorkoutKind.QUALITY, steps, null)
        } else {
            draft(date, WorkoutKind.EASY, easy, builder.easyNote).copy(session = true)
        }
    }

    /** Whether a week's [held] caps leave it two uncapped run days or fewer, so it is split evenly between them (AC 39). */
    private fun splitsEvenly(held: Held): Boolean = (schedule.runDays - held.skip).count { it !in held.caps } <= MIN_NON_QUALITY_RUNS

    /**
     * A long run of [units] beside [others], a week's other workouts: in a week with capped runs that leave it too few
     * uncapped runs to be held to the long-run share ([TrainingMethod.longRunPassesShare]) and past the share,
     * no longer than its longest uncapped other run, as the even split it is judged by needs. That run's extra or session
     * steps ride inside its whole units and may measure a little under them, so the long run takes the whole units it
     * measures. [units] in any other week, and in race week, whose share [raceLayout] keeps.
     */
    private fun evenSplitLong(
        units: Int,
        others: List<Draft>,
        roles: Roles,
    ): Int {
        val capped = others.filter(::isCapped)
        if (roles.runCap != null || capped.isEmpty()) return units
        val share = spec.method.longRunMaxShare * (units * unit + others.sumOf { it.volume })
        if (spec.method.longRunShareBinds(others.size + 1 - capped.size) || units * unit <= share + VolumeMath.VOLUME_EPSILON) return units
        val next = (others - capped.toSet()).maxOfOrNull { it.volume } ?: return units
        return minOf(units, wholeUnits(next))
    }

    /** Each plan day's run cap in the method's unit, as [PlanIntent.runCaps] records it ([HeldDays.hold]). */
    fun runCaps(): Map<LocalDate, Double> =
        generateSequence(spec.startDate) { it.plus(1, DateTimeUnit.DAY) }
            .takeWhile { it <= spec.endDate }
            .mapNotNull { date -> heldDays.hold(date)?.capUnits?.let { date to it * unit } }
            .toMap()

    /** Whether [draft] is an easy run its day holds to a cap (SPEC AC 33, 34, 51, 58; [PlanIntent.capsRun]). */
    private fun isCapped(draft: Draft): Boolean = draft.kind == WorkoutKind.EASY && heldDays.hold(draft.date)?.capUnits != null

    /** The whole units [step] takes out of the run it rides in. */
    private fun unitsOf(step: StepNode): Int = VolumeMath.ceilUnits(volumeOf(listOf(step), volumeUnit), unit)

    /** An easy run of [units] on [date]. */
    private fun easyRun(
        date: LocalDate,
        units: Int,
    ): Draft = draft(date, WorkoutKind.EASY, listOf(builder.easy(units, this)), builder.easyNote)

    /**
     * An easy run of [units] on [date], the method's [extra] (strides, hill sprints) riding inside its whole units, so
     * it is no longer than without; null when what is left beside [extra] falls under the method minimum.
     */
    private fun easyWith(
        date: LocalDate,
        units: Int,
        extra: StepNode,
    ): Draft? {
        val left = units - unitsOf(extra)
        if (left < shakeoutUnits) return null
        return draft(date, WorkoutKind.EASY, listOf(builder.easy(left, this), extra), builder.easyNote)
    }

    /** Whether a Base plan's full week [fullWeek] holds a session: from week ⌊N/2⌋ on, every other week (SPEC AC 116). */
    fun baseQualityWeek(fullWeek: Int): Boolean {
        val first = spec.buildWeeks / 2
        return fullWeek >= first && (fullWeek - first) % 2 == 0
    }

    /**
     * A Base plan's [weeks] with the builder's hill sprints (SPEC AC 115) on a plain easy run of each full week that is no
     * down week, on a day its time away and limited days leave alone, spread furthest from the week's other runs. The
     * reps ride inside the run's whole units ([easyWith]), so a week whose run would fall under the method minimum, or
     * whose long run they would take past the share, carries none; the builder's count goes on from the last week that
     * carried them. A week its caps split evenly carries none, as [build] gives it no extra on an uncapped run and a
     * capped run is held. Their walk backs count no distance, so the run carrying them is a little shorter than its
     * units, and a later run the spike guard held to it may then pass the guard: a week whose reps would put any run of
     * a plan whose runs keep the guard over it carries none either.
     */
    private fun withHillSprints(weeks: List<Week>): List<Week> {
        var hillWeeks = 0
        val result = weeks.toMutableList()
        val keepGuard = spikeGuard && firstSpike(weeks.flatMap { it.workouts }) == null

        fun hilled(week: Week): Week? {
            val fullWeek = spec.fullWeekOf(week.index)
            if (fullWeek == null || week.downWeek) return null
            val easy = week.workouts.filter { it.kind == WorkoutKind.EASY && !it.session }
            val hills = builder.hillSprints(fullWeek, hillWeeks, easy.size, bands) ?: return null
            val held = held(week.index)
            if (splitsEvenly(held)) return null
            val plain = easy.filter { it.steps.size == 1 && it.date.dayOfWeek !in held.blocked }.ifEmpty { return null }
            val others = (week.workouts - plain.toSet()).map { it.date.dayOfWeek }.toSet()
            val day = pickSpaced(plain.map { it.date.dayOfWeek }, 1, others).single()
            val run = plain.single { it.date.dayOfWeek == day }
            val hillRun = easyWith(run.date, wholeUnits(run.volume), hills) ?: return null
            val withHills = week.workouts.map { if (it === run) hillRun else it }
            if (longRunShareExceeded(withHills)) return null
            return Week(week.index, withHills, week.qualityDays, week.runLimit, week.downWeek, beforeAway = week.unscaled)
        }
        weeks.forEachIndexed { i, week ->
            val withHills = hilled(week) ?: return@forEachIndexed
            if (keepGuard && firstSpike(result.flatMapIndexed { j, it -> if (j == i) withHills.workouts else it.workouts }) != null) {
                return@forEachIndexed
            }
            hillWeeks++
            result[i] = withHills
        }
        return result
    }

    /**
     * The builder's sessions for [target] in week [index], their reps shrunk by sizing them for a lower target until
     * each fits in [limitUnits] (a quality session is a run for the per-run guard); null when none fits.
     */
    private fun sessionsWithin(
        index: Int,
        count: Int,
        target: Double,
        limitUnits: Int?,
    ): List<List<StepNode>>? {
        // Only full weeks plan sessions; the lead-in plans none.
        val fullWeek = checkNotNull(spec.fullWeekOf(index)) { "Week $index plans sessions but is no full week" }
        if (limitUnits == null) return builder.sessions(this, fullWeek, count, target)
        val limit = limitUnits * unit
        var t = target
        while (true) {
            val sessions = builder.sessions(this, fullWeek, count, t)
            val longest = sessions.orEmpty().maxOfOrNull { volumeOf(it, volumeUnit) } ?: 0.0
            if (longest <= limit + VolumeMath.VOLUME_EPSILON) return sessions
            if (t <= 0.0) return null
            // Scaling the target by the overshoot jumps close; the unit step guarantees progress.
            t = minOf(t - unit, t * limit / longest).coerceAtLeast(0.0)
        }
    }

    /**
     * [week]'s longest run when its per-run guard shortened it: built to the same target without the guard, the
     * week's longest run would be longer. Null for a week built without a guard or one the guard left alone.
     */
    fun guardedLongestRun(planned: Week): Double? {
        // The guard shortens the week as built, before its away days scale it.
        val week = planned.unscaled
        if (week.runLimit == null) return null
        val longest = week.workouts.maxOf { it.volume }
        val fullWeek = checkNotNull(spec.fullWeekOf(week.index)) { "Week ${week.index} is no full week" }
        val unguarded = week(week.index, minOf(spec.volumeCeiling, levels[fullWeek - 1]))
        return longest.takeIf { unguarded.workouts.maxOf { it.volume } > it + VolumeMath.VOLUME_EPSILON }
    }

    /**
     * [steps] with [units] more easy running split over the warm-up and cool-down. Each method writes these steps
     * in its volume unit (Daniels a distance in metres, Singles a time in seconds), so a unit adds to that amount.
     */
    private fun padded(
        steps: List<StepNode>,
        units: Int,
    ): List<StepNode> {
        if (units == 0) return steps
        val amounts = mapOf(StepIntensity.WARMUP to (units + 1) / 2, StepIntensity.COOLDOWN to units / 2)
        return steps.map { node ->
            val add = (node as? LeafStep)?.let { amounts[it.intensity] }
            when {
                add == null || node !is LeafStep -> node
                node.distanceM != null -> node.copy(distanceM = node.distanceM + add * unit)
                else -> node.copy(durationSec = checkNotNull(node.durationSec) + (add * unit).roundToInt())
            }
        }
    }

    /**
     * The last training week with every long run and quality session inside its taper window before the race turned
     * into a shakeout at the method minimum. The rest of the week keeps its volume less what the cut runs carried, so
     * an early-week race (Monday to Wednesday) tapers from the days before it instead of following a long run. No
     * run passes the long run it replaces; the shrunken week may put its longest run above the long-run share, the
     * one exception AC 61 then allows this plan (race week is trimmed so it never takes a second, consecutive one).
     * A week its away days scaled tapers on its own roles, its long run and sessions moved off its away days (AC 45),
     * and is held to its share of the week tapered as if it had none, as every scaled week is (AC 29).
     */
    private fun taper(
        week: Week,
        raceDate: LocalDate,
        runLimit: Double?,
    ): Week {
        val unscaled = taper(week.unscaled, fullWeekRoles, Double.POSITIVE_INFINITY, raceDate, runLimit)
        if (week === week.unscaled) return unscaled
        val bound = scaledTarget(unscaled)
        return keepingMinimum(rolesFor(week.index, bound)) { taper(week, it, bound, raceDate, runLimit) }
    }

    /**
     * [week] tapered on [roles] before the race on [raceDate] as [taper] describes, in all at most [bound], no run past
     * [runLimit].
     */
    private fun taper(
        week: Week,
        roles: Roles,
        bound: Double,
        raceDate: LocalDate,
        runLimit: Double?,
    ): Week {
        fun daysBefore(day: DayOfWeek) = daysBetweenLong(dateIn(week.index, day), raceDate)
        val longOut = roles.long?.takeIf { daysBefore(it) < HardDays.longRunWindow(spec.method, taper.raceWeek) }
        val qualityOut = week.qualityDays.filter { daysBefore(it) < spec.method.qualityMinDaysBeforeRace }
        val out = listOfNotNull(longOut) + qualityOut
        if (out.isEmpty()) {
            return if (week.volume <= bound + VolumeMath.VOLUME_EPSILON && runLimit == week.runLimit) {
                week
            } else {
                weekUnder(week.index, minOf(bound, week.volume), runLimit, roles)
            }
        }
        val cut = week.workouts.filter { it.date.dayOfWeek in out }.sumOf { it.volume }
        val longUnits = wholeUnits(week.workouts.filter { it.kind == WorkoutKind.LONG }.sumOf { it.volume })
        val taperRoles =
            roles.copy(
                long = roles.long.takeIf { it != longOut },
                quality = roles.quality - qualityOut.toSet(),
                shakeouts = out,
                runCap = longUnits,
            )
        // The shakeouts sit outside the target, so the bound leaves room for them.
        val shakeouts = out.size * volumeOf(listOf(builder.easy(shakeoutUnits, this)), volumeUnit)
        return week(week.index, minOf(week.volume - cut, bound - shakeouts), taperRoles, runLimit)
    }

    fun dateIn(
        weekIndex: Int,
        day: DayOfWeek,
    ): LocalDate = spec.folderStart.plus(weekIndex, DateTimeUnit.WEEK).plus(day.ordinal, DateTimeUnit.DAY)

    private fun draft(
        date: LocalDate,
        kind: WorkoutKind,
        steps: List<StepNode>,
        note: String?,
    ) = Draft(date, kind, steps, note, volumeOf(steps, volumeUnit))

    /** [draft] titled, encoded and dated against the folder Monday, as intervals.icu dates it (SPEC AC 131). */
    fun planned(draft: Draft): PlannedWorkout {
        val encoded = WorkoutEncoder.encode(draft.steps, spec.distanceUnit)
        return PlannedWorkout(
            day = daysBetweenLong(spec.folderStart, draft.date).toInt(),
            date = draft.date,
            weekIndex = (daysBetweenLong(spec.folderStart, draft.date) / DAYS_PER_WEEK).toInt(),
            kind = draft.kind,
            steps = draft.steps,
            name = TitleDeriver.derive(WorkoutDoc(draft.steps), null, spec.method.titleStyle, spec.distanceUnit),
            description = if (draft.note == null) encoded else "${draft.note}\n\n$encoded",
            volume = draft.volume,
        )
    }

    /**
     * Whether [training] and [raceWeek] keep the plan's invariants: every run keeps the method minimum and the spike guard
     * ([RunSpikeGuard]), no week passes the ceiling, the longest easy or long run passes the long-run share in no more than the allowed, non-consecutive
     * full weeks (AC 61, 134), and the method's shape holds over the full weeks, the weeks built around time away
     * ([PlanIntent.heldWeekIndexes]) left out of the share and shape checks they cannot keep (AC 39, 182).
     */
    fun fits(
        training: List<Week>,
        raceWeek: List<Draft>,
    ): Boolean {
        val method = spec.method
        // A race longer than the athlete's current week is left out of the ceiling where rule 1 leaves it out.
        val volumes =
            training.map { it.volume } +
                raceWeek
                    .filterNot { it.kind == WorkoutKind.RACE && ProgressionRule.raceLeftOutOfVolume(it.volume, spec.currentVolume) }
                    .sumOf { it.volume }
        // The shape judges race week by its training, as rule 5 does ([shapeVolume]).
        val shapeVolumes =
            training.map { it.volume } +
                shapeVolume(
                    raceWeek.sumOf { it.volume },
                    raceWeek.filter { it.kind == WorkoutKind.RACE }.map { it.volume to (it.date == spec.raceDate) },
                    spec.currentVolume,
                )
        // Full-week positions of the weeks built around time away, race week included.
        val away = (heldWeeks + spikeHeldWeeks).filter { it >= spec.leadInWeeks }.map { it - spec.leadInWeeks }.toSet()
        val recovery = !spec.goal.type.hasLongRuns
        val exceptions =
            (
                training.drop(spec.leadInWeeks).map { it.workouts } +
                    listOf(
                        raceWeek,
                    )
            ).withIndex()
                // A week without a long run takes no share check: one its away days left without one (AC 39), one its
                // limited weekdays leave too few run days for one (AC 40, 58), and every recovery week (AC 126), which
                // the analysis does not hold to the share either ([PlanType.hasLongRuns]).
                .filterNot { (i, workouts) ->
                    (i in away || fullWeekRoles.long == null || recovery) && workouts.none { it.kind == WorkoutKind.LONG }
                }.filter { longRunShareExceeded(it.value, upperShare = !spec.goal.type.hasRace || it.index < spec.buildWeeks) }
                .map { it.index }
        return keepsMinimum(training.flatMap { it.workouts } + raceWeek) &&
            (!spikeGuard || firstSpike(training.flatMap { it.workouts } + raceWeek) == null) &&
            volumes.all { it <= spec.volumeCeiling + VolumeMath.VOLUME_EPSILON } &&
            exceptions.size <= method.longRunExceptionAllowance &&
            exceptions.zipWithNext().none { (a, b) -> b == a + 1 } &&
            when (spec.goal.type) {
                PlanType.RACE -> builder.shapeHolds(shapeVolumes.drop(spec.leadInWeeks), spec.buildWeeks - 1, away)
                PlanType.BASE -> baseShapeHolds(training)
                PlanType.MAINTENANCE, PlanType.POST_RACE -> true
            }
    }

    /**
     * AC 112 on a Base plan's [training] weeks: among the full weeks that are no down week, hold no away, limited or
     * return-window day and are not [spikeHeldWeeks], the volume never falls from one week to the next, and the last is the largest. A hill-sprint
     * run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
     */
    private fun baseShapeHolds(training: List<Week>): Boolean {
        val clean = training.drop(spec.leadInWeeks).filter { !it.downWeek && it.index !in heldWeeks && it.index !in spikeHeldWeeks }
        val volume = { week: Week -> week.unscaled.volume }
        val last = clean.lastOrNull() ?: return true
        return clean.zipWithNext().none { (a, b) -> b.index == a.index + 1 && volume(b) < volume(a) - VolumeMath.VOLUME_EPSILON } &&
            clean.all { volume(it) <= volume(last) + VolumeMath.VOLUME_EPSILON }
    }
}

/** A spec's built plan: its training weeks (taper applied) and race week, race last. */
internal class Layout(
    val plan: PlanContext,
    val training: List<Week>,
    private val raceWeek: List<Draft>,
) {
    fun workouts(): List<Draft> = training.flatMap { it.workouts } + raceWeek

    fun fits(): Boolean = plan.fits(training, raceWeek)
}

internal fun schedule(spec: PlanSpec): Schedule {
    val available = DayOfWeek.entries - spec.unavailableDays
    val longRunDay = spec.longRunDay
    val long = setOf(longRunDay)
    val otherRunDays = pickSpaced(available - long, spec.runsPerWeek - 1, long)
    val qualityCount =
        minOf(
            spec.goal.type.sessionsPerWeek(spec.method.maxQualitySessionsPerWeek(spec.runsPerWeek)),
            spec.runsPerWeek - MIN_NON_QUALITY_RUNS,
        )
    // The race itself is exempt from unavailability; the runs before it are not. A plan without a race has no race week.
    val raceWeekEasyDays =
        spec.raceDate?.dayOfWeek?.let { day ->
            val raceDay = day
            val beforeRace = available.filter { it < raceDay }
            pickSpaced(beforeRace, minOf(spec.runsPerWeek - 1, beforeRace.size), setOf(raceDay))
        }
    return Schedule(
        runDays = (otherRunDays + longRunDay).sorted(),
        qualityDays = pickSpaced(otherRunDays, qualityCount, long),
        raceWeekEasyDays = raceWeekEasyDays.orEmpty(),
    )
}

/**
 * The [count] [candidates] that, with [fixed], spread most evenly round the week: the smallest gap is maximised,
 * then the next smallest, so a quality day lands away from the long run. Ties go to the earliest weekdays.
 */
internal fun pickSpaced(
    candidates: List<DayOfWeek>,
    count: Int,
    fixed: Set<DayOfWeek>,
): List<DayOfWeek> =
    combinations(candidates, count.coerceIn(0, candidates.size)).maxWith(compareBy(GAPS_ORDER) { gaps(it + fixed) }).sorted()

private val GAPS_ORDER = Comparator<List<Int>> { a, b -> a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0 }

/** Days between consecutive [days] round the week, smallest first. */
private fun gaps(days: Collection<DayOfWeek>): List<Int> {
    // A lead-in with neither a long run nor a session may keep none of its easy days.
    if (days.isEmpty()) return emptyList()
    val sorted = days.map { it.ordinal }.sorted()
    return (sorted.zipWithNext { a, b -> b - a } + (DAYS_PER_WEEK - sorted.last() + sorted.first())).sorted()
}

private fun <T> combinations(
    items: List<T>,
    k: Int,
): List<List<T>> =
    if (k == 0) {
        listOf(emptyList())
    } else {
        items.indices.flatMap { i -> combinations(items.drop(i + 1), k - 1).map { listOf(items[i]) + it } }
    }

/** [units] split over [count] runs as evenly as whole units allow, spare units to the earliest runs. */
internal fun distribute(
    units: Int,
    count: Int,
): List<Int> = List(count) { units / count + if (it < units % count) 1 else 0 }

/** Total volume of [steps] in [unit], repeats expanded, walks counted only with [walksCounted] ([LeafStep.volume]). */
internal fun volumeOf(
    steps: List<StepNode>,
    unit: VolumeUnit,
    walksCounted: Boolean = false,
): Double = WorkoutDoc(steps).leaves().sumOf { it.volume(unit, walksCounted) }
