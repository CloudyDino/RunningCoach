package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

enum class WorkoutKind { EASY, LONG, QUALITY, RACE }

/** One generated workout; [day] is its offset from [PlanSpec.folderStart] and [volume] is in the method's unit. */
data class PlannedWorkout(
    val day: Int,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val steps: List<StepNode>,
    val name: String,
    val description: String,
    val volume: Double,
)

/** Where a week sits on the plan's volume curve (SPEC AC 144). */
enum class PlanPhaseName { BASE, BUILD, PEAK, TAPER }

/**
 * One plan week: [index] is its offset in weeks from [PlanSpec.folderStart], [fullWeek] its full-week number (week 1
 * is the first; null with a null [phase] for the partial lead-in week), [volume] its total in the method's unit, race
 * included. [downWeek] is the down-week hook (SPEC AC 81).
 */
data class PlannedWeek(
    val index: Int,
    val fullWeek: Int?,
    val phase: PlanPhaseName?,
    val downWeek: Boolean = false,
    val volume: Double,
)

/**
 * A generated plan, workouts in day order; every pace is from [bands] except the race's [TrainingMethod.raceBand].
 * [weeks] lists every week through race week; [longestWeek1Run] is full week 1's longest run when the per-run guard
 * shortened a week-1 run (SPEC AC 61), else null.
 */
data class GeneratedPlan(
    val spec: PlanSpec,
    val bands: MethodBands,
    val workouts: List<PlannedWorkout>,
    val weeks: List<PlannedWeek>,
    val longestWeek1Run: Double?,
) {
    fun weekVolume(weekIndex: Int): Double = workouts.volumeIn(weekIndex)

    fun weekVolumeExcludingRace(weekIndex: Int): Double =
        workouts.filter { it.weekIndex == weekIndex && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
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
        // `R/AGENTS.md` §7: a builder refuses a plan whose start, race date and length disagree.
        require(spec.weeks == PlanRequestValidator.planWeeks(spec.startDate, spec.raceDate)) {
            "Plan start ${spec.startDate}, race ${spec.raceDate} and ${spec.weeks} weeks disagree"
        }
        val layout = layout(spec)
        require(layout.fits()) { "Ceiling ${spec.volumeCeiling} does not fit the plan; see PlanRequestValidator.minimumCeiling" }
        val workouts = layout.workouts().map { layout.plan.planned(it) }.sortedBy { it.day }
        val levels = layout.plan.levels
        val weeks =
            (0 until spec.weeks).map { index ->
                val fullWeek = spec.fullWeekOf(index)
                PlannedWeek(
                    index = index,
                    fullWeek = fullWeek,
                    phase = fullWeek?.let { phase(it, spec.buildWeeks, levels) },
                    volume = workouts.volumeIn(index),
                )
            }
        val longestWeek1Run = layout.plan.guardedLongestRun(layout.training[spec.weekIndex(1)])
        return GeneratedPlan(spec, layout.plan.bands, workouts, weeks, longestWeek1Run)
    }

    /** BASE before the first level rise, BUILD until the week before the peak, PEAK at week B, TAPER after it. */
    private fun phase(
        fullWeek: Int,
        buildWeeks: Int,
        levels: List<Double>,
    ): PlanPhaseName =
        when {
            fullWeek > buildWeeks -> PlanPhaseName.TAPER
            fullWeek == buildWeeks -> PlanPhaseName.PEAK
            levels[fullWeek - 1] > levels.first() -> PlanPhaseName.BUILD
            else -> PlanPhaseName.BASE
        }

    /**
     * The safe-ramp peak: [spec]'s week-B volume built with no effective ceiling, so only the progression rule and
     * the per-run guard bound it (SPEC AC 54, 144). Read from the built weeks whether or not the plan fits, so the
     * validator can ask it of any spec. A plan too short for a build week never rises above full week 1's level, the
     * current volume, so that is its peak.
     */
    fun safeRampPeak(spec: PlanSpec): Double {
        if (spec.buildWeeks == 0) return spec.currentVolume
        return layout(spec.copy(volumeCeiling = LARGEST_CEILING)).training[spec.peakWeekIndex].volume
    }

    /**
     * The ceiling below which [fitsAt] never holds for [spec]: every full week runs the long run and at least one easy
     * run, each at least the method minimum, so no smaller ceiling holds such a week.
     */
    fun ceilingFloor(spec: PlanSpec): Double = MIN_NON_QUALITY_RUNS * spec.method.easyRunMinimum

    /**
     * Whether [spec]'s plan fits within [ceiling]: every run keeps the method minimum, no run passes the long-run
     * share, sessions fit their caps and race week still tapers.
     */
    fun fitsAt(
        spec: PlanSpec,
        ceiling: Double,
    ): Boolean = layout(spec.copy(volumeCeiling = ceiling)).fits()

    private fun layout(spec: PlanSpec): Layout {
        val builder =
            when (spec.method.id) {
                MethodId.DANIELS -> DanielsPlanBuilder
                MethodId.SINGLES -> SinglesPlanBuilder
            }
        return PlanContext(spec, spec.method.bands(spec.anchorVdot), schedule(spec), builder).layout()
    }
}

/** A workout before it is titled and encoded. */
internal data class Draft(
    val date: LocalDate,
    val kind: WorkoutKind,
    val steps: List<StepNode>,
    val note: String?,
    val volume: Double,
)

/**
 * A built training week. [easyUnits] are its regular easy runs in whole units; [qualityDays] the days that got a
 * session; [complete] is false when the method plans a session this week but none fits; [runLimit] is the per-run
 * guard it was built under, or null.
 */
internal class Week(
    val index: Int,
    val workouts: List<Draft>,
    val easyUnits: List<Int>,
    val qualityDays: List<DayOfWeek>,
    val complete: Boolean,
    val runLimit: Double?,
) {
    val volume: Double = workouts.sumOf { it.volume }
}

/**
 * Which days of a training week carry the long run (null: none), the quality sessions and the pre-race shakeouts;
 * [runCap] in whole units caps every run instead of the long-run share of the week (the taper week, the lead-in).
 */
internal data class Roles(
    val long: DayOfWeek?,
    val quality: List<DayOfWeek>,
    val shakeouts: List<DayOfWeek> = emptyList(),
    val runCap: Int? = null,
)

/**
 * One method's part of plan construction: its quality sessions, race-week budget, rounding unit and easy step. The
 * volume curve, week skeleton, the taper before the race and race week are shared ([PlanContext]).
 */
internal interface MethodPlanBuilder {
    /** Whole amount every run is sized in, in the method's volume unit (a tenth of a mile, a minute). */
    val roundingUnit: Double

    /** Text line above every easy and long run, or null. */
    val easyNote: String?

    fun easy(
        units: Int,
        bands: MethodBands,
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

    /** Steps added to one easy run every training week, and that run's day; null for none. */
    fun extra(plan: PlanContext): Pair<DayOfWeek, StepNode>? = null

    /** The most race week's easy runs may total, given the plan's peak, the last training week's and the race's volume. */
    fun raceWeekBudget(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double

    /** Whether the method's own weekly-volume shape holds; [weekVolumes] ends with race week. */
    fun shapeHolds(weekVolumes: List<Double>): Boolean = true
}

// Every method's long run starts at this share of its week's target and grows only to fit the easy runs under it.
private const val LONG_RUN_SHARE = 0.30

// Taper weeks F-2 and F-1 as shares of the peak week's volume (SPEC AC 55).
internal val TAPER_SHARES = listOf(0.88, 0.76)

// The long run plus at least one easy run, so quality days never fill a week.
private const val MIN_NON_QUALITY_RUNS = 2

// Floors land a hair under the exact quotient, so a total summed from floored parts never exceeds its budget by
// float error.
private const val FLOOR_SLACK = 1e-6

// Whole units a week's floored runs may fall short of its target by.
private const val ROUNDING_LOSS_UNITS = 2

// Float tolerance on volume comparisons in [PlanContext.fits].
private const val VOLUME_EPSILON = 1e-6

private val DAYS_PER_WEEK = DayOfWeek.entries.size

/** One spec's plan under construction: the shared week skeleton, taper and race week around a method's builder. */
internal class PlanContext(
    val spec: PlanSpec,
    val bands: MethodBands,
    val schedule: Schedule,
    private val builder: MethodPlanBuilder,
) {
    val unit = builder.roundingUnit

    // A week's floored runs fall short of its target by under one unit; two leave float headroom.
    val roundingLoss = ROUNDING_LOSS_UNITS * unit
    private val volumeUnit = spec.method.volumeUnit
    private val shakeoutUnits = ceil(spec.method.easyRunMinimum / unit - FLOOR_SLACK).toInt()

    /** One run's share of a build rise and of the per-run guard's headroom (SPEC AC 48, 56). */
    val perSessionStep = ProgressionRule.perSessionStep(volumeUnit, bands.e.fastSecPerMi)

    /** The progression rule's unguarded levels for full weeks 1..B; a recent injury rules out regain (SPEC AC 144, 150). */
    val levels: List<Double> =
        ProgressionRule.levels(
            spec.currentVolume,
            spec.establishedVolume.takeUnless { spec.recentInjury },
            spec.runsPerWeek,
            perSessionStep,
            spec.buildWeeks,
        )

    private val baselineRun =
        ProgressionRule.baselineRun(
            spec.recentLongestRun,
            spec.currentVolume,
            spec.runsPerWeek,
            floor = spec.currentVolumeEdited,
            roundingStep = ProgressionRule.volumeStep(volumeUnit),
        )

    /** The longest any run may be, given [previousRuns], the run volumes of every earlier plan week (SPEC AC 56). */
    fun perRunLimit(previousRuns: List<Double>): Double =
        ProgressionRule.perRunLimit(baselineRun, previousRuns.maxOrNull() ?: 0.0, perSessionStep)

    /**
     * Full week [fullWeek]'s target, for weeks 1..B: the least of the ceiling, the week's progression level and the
     * week's runs each at [perRunLimit] after [previousRuns] (SPEC AC 44, 52, 144).
     */
    fun target(
        fullWeek: Int,
        previousRuns: List<Double>,
    ): Double = minOf(spec.volumeCeiling, levels[fullWeek - 1], spec.runsPerWeek * perRunLimit(previousRuns))

    /**
     * The [leadIn] week, if any, then full weeks 1..B at their [target]s, so week B peaks (SPEC AC 51, 53), then the
     * taper weeks at [TAPER_SHARES] of that peak (AC 55), each also a unit under the week before. Every full week's
     * runs keep [perRunLimit] of the full weeks before it. A build week whose rounding lands above the peak is rebuilt
     * under the peak's volume.
     */
    private fun progressionWeeks(): List<Week> {
        val runs = mutableListOf<Double>()

        fun next(
            index: Int,
            target: Double,
        ) = weekUnder(index, target, perRunLimit(runs)).also { built -> runs += built.workouts.map { it.volume } }
        val build = (1..spec.buildWeeks).map { next(spec.weekIndex(it), target(it, runs)) }
        val peak = build.last()
        val ramp = build.dropLast(1).map { if (it.volume > peak.volume) weekUnder(it.index, peak.volume, it.runLimit) else it }
        val taper =
            TAPER_SHARES
                .runningFold(peak) { previous, share -> next(previous.index + 1, minOf(share * peak.volume, previous.volume - unit)) }
                .drop(1)
        return listOfNotNull(leadIn()) + ramp + peak + taper
    }

    /**
     * Week [index] as close under [bound] as rounding allows: the largest of the weeks built for [bound] and for up to
     * [roundingLoss] above it that lands at or under [bound], else the week built for [bound]. A week built for
     * [bound] alone may land nearly [roundingLoss] short, and a week rebuilt under a peak that is itself short would
     * then miss its target by more than a unit (SPEC AC 44, 55).
     */
    private fun weekUnder(
        index: Int,
        bound: Double,
        runLimit: Double?,
    ): Week {
        val candidates = (0..ROUNDING_LOSS_UNITS).map { week(index, bound + it * unit, runLimit = runLimit) }
        return candidates.filter { it.volume <= bound }.maxByOrNull { it.volume } ?: candidates.first()
    }

    /**
     * Week 0 when the plan starts after its folder Monday, else null: easy runs on the schedule's run days from the
     * start date on, a long run only when its day is one of them, no quality session, and full week 1's starting
     * volume prorated by those days (SPEC AC 132-134). A lead-in is no build week (AC 144), so its runs leave the full
     * weeks' per-run cap alone and every full week is the same whatever the start weekday (AC 135).
     */
    private fun leadIn(): Week? {
        if (spec.leadInWeeks == 0) return null
        val runDays = schedule.runDays.count { started(0, it) }
        val roles = Roles(spec.longRunDay.takeIf { started(0, it) }, quality = emptyList(), runCap = limitUnits(perRunLimit(emptyList())))
        return week(0, target(1, emptyList()) * runDays / spec.runsPerWeek, roles)
    }

    /** Whether [day] of week [weekIndex] falls on or after the plan's start date; only the lead-in has days before it. */
    private fun started(
        weekIndex: Int,
        day: DayOfWeek,
    ): Boolean = !dateIn(weekIndex, day).isBefore(spec.startDate)

    /** Whole units a run may take under [runLimit], kept from dropping one by float error. */
    private fun limitUnits(runLimit: Double): Int = floorUnits(runLimit + FLOOR_SLACK * unit, unit)

    /** The method's training weeks, the taper applied to the last of them, then race week. */
    fun layout(): Layout {
        val weeks = progressionWeeks()
        val training = weeks.dropLast(1) + taper(weeks.last())
        val last = training.last()
        val raceStep = LeafStep(StepLabels.RACE, null, spec.raceDistanceM, DistanceUnit.KM, raceBand(), StepIntensity.INTERVAL)
        val race = draft(spec.raceDate, WorkoutKind.RACE, listOf(raceStep), null)
        val budget = builder.raceWeekBudget(this, weeks[spec.peakWeekIndex].volume, last.volume, race.volume)
        // No run longer than the last week's longest, so race week reaches its share (AC 55) without lengthening one.
        val runCap = floorUnits((last.workouts.maxOfOrNull { it.volume } ?: 0.0) + FLOOR_SLACK * unit, unit)
        val raceWeekDays = schedule.raceWeekEasyDays
        val runs = raceWeekDays.zip(distribute(floorUnits(budget, unit).coerceAtLeast(0), raceWeekDays.size).map { minOf(it, runCap) })
        val kept = if (longRunShareExceeded(last.workouts)) withinShare(runs, race.volume) else runs
        val raceWeek =
            kept.map { (day, units) ->
                draft(dateIn(training.size, day), WorkoutKind.EASY, listOf(builder.easy(units, bands)), builder.easyNote)
            }
        return Layout(this, training, raceWeek + race)
    }

    /**
     * Race week's [runs] (day, units) shortened, longest first, until the longest keeps the long-run share of race
     * week with the race's [raceVolume]: the taper week took AC 61's exception, so race week may not take a second.
     * A run that would drop under the method minimum is dropped instead, the one nearest the race first.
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
                kept.removeAt(kept.lastIndex)
            }
        }
        return kept
    }

    /** Whether a week's longest easy or long run passes the method's long-run share of the week (AC 61). */
    private fun longRunShareExceeded(workouts: List<Draft>): Boolean {
        val volume = workouts.sumOf { it.volume }
        return workouts.any {
            (it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG) &&
                it.volume > spec.method.longRunMaxShare * volume + VOLUME_EPSILON
        }
    }

    private fun raceBand() = spec.method.raceBand(spec.anchorVdot, spec.raceDistanceM)

    /**
     * Week [index] at about [target]: the long run, the method's sessions and easy runs sharing the rest, no easy
     * run longer than the long run, no run above the method's long-run share and, with a [runLimit], no run, session
     * included, above it (SPEC AC 56). A target the week's runs cannot hold under those caps is lowered until they
     * can, so the week comes in under its target.
     */
    fun week(
        index: Int,
        target: Double,
        roles: Roles = Roles(spec.longRunDay, schedule.qualityDays),
        runLimit: Double? = null,
    ): Week {
        var t = target
        while (true) {
            val (week, shakeouts) = assemble(index, t, roles, runLimit)
            val structured = week.volume - shakeouts
            if (structured >= t - roundingLoss || t <= roundingLoss) return week
            t = floorUnits(structured, unit) * unit
        }
    }

    /** The week at exactly [target] and the volume of its shakeouts, which sit outside the target. */
    private fun assemble(
        index: Int,
        target: Double,
        roles: Roles,
        runLimit: Double?,
    ): Pair<Week, Double> {
        val limitUnits = runLimit?.let(::limitUnits)
        val sessions = sessionsWithin(index, roles.quality.size, target, limitUnits)
        val qualityDays = if (sessions.isNullOrEmpty()) emptyList() else roles.quality
        val easyDays =
            (schedule.runDays - setOfNotNull(roles.long) - qualityDays.toSet() - roles.shakeouts.toSet()).filter { started(index, it) }
        val extra = builder.extra(this)?.takeIf { it.first in easyDays }
        // The extra rides inside its run's share, so a run with strides is no longer than any other easy run.
        val extraUnits = extra?.let { ceil(volumeOf(listOf(it.second), volumeUnit) / unit - FLOOR_SLACK).toInt() } ?: 0
        val available = floorUnits(target - sessions.orEmpty().sumOf { volumeOf(it, volumeUnit) }, unit).coerceAtLeast(0)
        val shakeouts =
            roles.shakeouts.map {
                draft(dateIn(index, it), WorkoutKind.EASY, listOf(builder.easy(shakeoutUnits, bands)), builder.easyNote)
            }
        val shakeoutVolume = shakeouts.sumOf { it.volume }
        val shareCap =
            roles.runCap ?: floorUnits(spec.method.longRunMaxShare * (target + shakeoutVolume - roundingLoss), unit).coerceAtLeast(0)
        val maxRun = limitUnits?.let { minOf(shareCap, it) } ?: shareCap
        val nonQualityRuns = easyDays.size + if (roles.long == null) 0 else 1
        // The long run grows past its share only as far as the easy runs need to stay under it.
        val long = roles.long?.let { minOf(maxRun, maxOf(floorUnits(LONG_RUN_SHARE * target, unit), ceilDiv(available, nonQualityRuns))) }
        val runCap = long ?: maxRun
        val easyUnits = distribute((available - (long ?: 0)).coerceAtLeast(0), easyDays.size).map { minOf(it, runCap) }
        // What capped easy runs cannot carry lengthens the sessions' warm-up and cool-down, each session still no
        // longer than the long run; the rest is left unplanned.
        val spare = available - (long ?: 0) - easyUnits.sum()
        val padded =
            sessions.orEmpty().zip(distribute(spare, sessions.orEmpty().size)) { steps, units ->
                padded(steps, minOf(units, floorUnits(runCap * unit - volumeOf(steps, volumeUnit), unit).coerceAtLeast(0)))
            }
        val longRun = builder.easy(long ?: 0, bands).copy(label = StepLabels.LONG)
        val workouts =
            listOfNotNull(roles.long?.let { draft(dateIn(index, it), WorkoutKind.LONG, listOf(longRun), builder.easyNote) }) +
                qualityDays.zip(padded) { day, steps -> draft(dateIn(index, day), WorkoutKind.QUALITY, steps, null) } +
                easyDays.zip(easyUnits) { day, units ->
                    val steps =
                        if (extra != null && day == extra.first) {
                            listOf(builder.easy((units - extraUnits).coerceAtLeast(0), bands), extra.second)
                        } else {
                            listOf(builder.easy(units, bands))
                        }
                    draft(dateIn(index, day), WorkoutKind.EASY, steps, builder.easyNote)
                } + shakeouts
        val week = Week(index, workouts.sortedBy { it.date }, easyUnits, qualityDays, complete = sessions != null, runLimit)
        return week to shakeoutVolume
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
        if (count == 0) return emptyList()
        // Only full weeks plan sessions; the lead-in plans none.
        val fullWeek = checkNotNull(spec.fullWeekOf(index)) { "Week $index plans sessions but is no full week" }
        if (limitUnits == null) return builder.sessions(this, fullWeek, count, target)
        val limit = limitUnits * unit
        var t = target
        while (true) {
            val sessions = builder.sessions(this, fullWeek, count, t)
            val longest = sessions.orEmpty().maxOfOrNull { volumeOf(it, volumeUnit) } ?: 0.0
            if (longest <= limit + VOLUME_EPSILON) return sessions
            if (t <= 0.0) return null
            // Scaling the target by the overshoot jumps close; the unit step guarantees progress.
            t = minOf(t - unit, t * limit / longest).coerceAtLeast(0.0)
        }
    }

    /**
     * [week]'s longest run when its per-run guard shortened it: built to the same target without the guard, the
     * week's longest run would be longer. Null for a week built without a guard or one the guard left alone.
     */
    fun guardedLongestRun(week: Week): Double? {
        if (week.runLimit == null) return null
        val longest = week.workouts.maxOf { it.volume }
        val fullWeek = checkNotNull(spec.fullWeekOf(week.index)) { "Week ${week.index} is no full week" }
        val unguarded = week(week.index, minOf(spec.volumeCeiling, levels[fullWeek - 1]))
        return longest.takeIf { unguarded.workouts.maxOf { it.volume } > it + VOLUME_EPSILON }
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
     */
    private fun taper(week: Week): Week {
        fun daysBefore(day: DayOfWeek) = ChronoUnit.DAYS.between(dateIn(week.index, day), spec.raceDate)
        val longOut = spec.longRunDay.takeIf { daysBefore(it) < spec.method.longRunMinDaysBeforeRace }
        val qualityOut = week.qualityDays.filter { daysBefore(it) < spec.method.qualityMinDaysBeforeRace }
        val out = listOfNotNull(longOut) + qualityOut
        if (out.isEmpty()) return week
        val cut = week.workouts.filter { it.date.dayOfWeek in out }.sumOf { it.volume }
        val longUnits = floorUnits(week.workouts.filter { it.kind == WorkoutKind.LONG }.sumOf { it.volume } + FLOOR_SLACK * unit, unit)
        val roles = Roles(spec.longRunDay.takeIf { it != longOut }, schedule.qualityDays - qualityOut.toSet(), out, longUnits)
        return week(week.index, week.volume - cut, roles, week.runLimit)
    }

    fun dateIn(
        weekIndex: Int,
        day: DayOfWeek,
    ): LocalDate = spec.folderStart.plusWeeks(weekIndex.toLong()).with(TemporalAdjusters.nextOrSame(day))

    private fun draft(
        date: LocalDate,
        kind: WorkoutKind,
        steps: List<StepNode>,
        note: String?,
    ) = Draft(date, kind, steps, note, volumeOf(steps, volumeUnit))

    /** [draft] titled, encoded and dated against the folder Monday, as intervals.icu dates it (SPEC AC 131). */
    fun planned(draft: Draft): PlannedWorkout {
        val encoded = WorkoutEncoder.encode(draft.steps)
        return PlannedWorkout(
            day = ChronoUnit.DAYS.between(spec.folderStart, draft.date).toInt(),
            date = draft.date,
            weekIndex = ChronoUnit.WEEKS.between(spec.folderStart, draft.date).toInt(),
            kind = draft.kind,
            steps = draft.steps,
            name = TitleDeriver.derive(WorkoutDoc(draft.steps), null, spec.method.titleStyle),
            description = if (draft.note == null) encoded else "${draft.note}\n\n$encoded",
            volume = draft.volume,
        )
    }

    /**
     * Whether [training] and [raceWeek] keep the plan's invariants: every session fits, every run keeps the method
     * minimum, no week passes the ceiling, the longest easy or long run passes the long-run share in no more than the
     * allowed, non-consecutive full weeks (AC 61, 134), and the method's shape holds over the full weeks.
     */
    fun fits(
        training: List<Week>,
        raceWeek: List<Draft>,
    ): Boolean {
        val method = spec.method
        val runs = (training.flatMap { it.workouts } + raceWeek).filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }
        val volumes = training.map { it.volume } + raceWeek.sumOf { it.volume }
        val exceptions =
            (
                training.drop(spec.leadInWeeks).map { it.workouts } +
                    listOf(
                        raceWeek,
                    )
            ).withIndex().filter { longRunShareExceeded(it.value) }.map { it.index }
        return training.all { it.complete } &&
            runs.all { volumeOf(it.steps.take(1), volumeUnit) >= method.easyRunMinimum - VOLUME_EPSILON } &&
            volumes.all { it <= spec.volumeCeiling + VOLUME_EPSILON } &&
            exceptions.size <= method.longRunExceptionAllowance &&
            exceptions.zipWithNext().none { (a, b) -> b == a + 1 } &&
            builder.shapeHolds(volumes.drop(spec.leadInWeeks))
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
    val long = setOf(spec.longRunDay)
    val otherRunDays = pickSpaced(available - long, spec.runsPerWeek - 1, long)
    val qualityCount = minOf(spec.method.maxQualitySessionsPerWeek(spec.runsPerWeek), spec.runsPerWeek - MIN_NON_QUALITY_RUNS)
    val raceDay = spec.raceDate.dayOfWeek
    // The race itself is exempt from unavailability; the runs before it are not.
    val beforeRace = available.filter { it < raceDay }
    return Schedule(
        runDays = (otherRunDays + spec.longRunDay).sorted(),
        qualityDays = pickSpaced(otherRunDays, qualityCount, long),
        raceWeekEasyDays = pickSpaced(beforeRace, minOf(spec.runsPerWeek - 1, beforeRace.size), setOf(raceDay)),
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
): List<DayOfWeek> = combinations(candidates, count).maxWith(compareBy(GAPS_ORDER) { gaps(it + fixed) }).sorted()

private val GAPS_ORDER = Comparator<List<Int>> { a, b -> a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0 }

/** Days between consecutive [days] round the week, smallest first. */
private fun gaps(days: Collection<DayOfWeek>): List<Int> {
    val sorted = days.map { it.value }.sorted()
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

/** Whole [unit]s that fit in [value], rounded down so no week exceeds its budget. */
internal fun floorUnits(
    value: Double,
    unit: Double,
): Int = floor(value / unit - FLOOR_SLACK).toInt()

private fun ceilDiv(
    units: Int,
    count: Int,
): Int = (units + count - 1) / count

/** [units] split over [count] runs as evenly as whole units allow, spare units to the earliest runs. */
internal fun distribute(
    units: Int,
    count: Int,
): List<Int> = List(count) { units / count + if (it < units % count) 1 else 0 }

/** Total volume of [steps] in [unit], repeats expanded. */
internal fun volumeOf(
    steps: List<StepNode>,
    unit: VolumeUnit,
): Double = WorkoutDoc(steps).leaves().sumOf { it.volume(unit) }
