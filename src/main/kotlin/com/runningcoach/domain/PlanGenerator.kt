package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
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
 * included. [downWeek] marks a placed down week (SPEC AC 100).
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

    fun weekVolumeExcludingRace(weekIndex: Int): Double =
        workouts.filter { it.weekIndex == weekIndex && it.kind != WorkoutKind.RACE }.sumOf { it.volume }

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
        // `R/AGENTS.md` §7: a builder refuses a plan whose start, race date and length disagree.
        require(spec.raceDate == null || spec.weeks == PlanRequestValidator.planWeeks(spec.startDate, spec.raceDate)) {
            "Plan start ${spec.startDate}, race ${spec.raceDate} and ${spec.weeks} weeks disagree"
        }
        val layout = layout(spec)
        require(layout.fits()) { "Ceiling ${spec.volumeCeiling} does not fit the plan; see PlanRequestValidator.minimumCeiling" }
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
                planType = spec.planType,
                downWeekEvery = spec.downWeekEvery,
                downWeekIndexes = downWeeks,
                replacedLongestRuns = layout.plan.builtLongestRuns.filterKeys { it in downWeeks },
                runDays = layout.plan.schedule.runDays,
                longRunDay = spec.longRunDay,
                limitedWeekdays = spec.limitedWeekdays,
                weekLevels = levels,
                levelBeforeWeek1 = spec.currentVolume,
            )
        val laterRaceNote = LaterRaceNote.of(spec, intent.returnWindows(spec.startDate))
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
            !spec.planType.hasRace -> PlanPhaseName.BASE
            fullWeek > spec.buildWeeks -> PlanPhaseName.TAPER
            fullWeek == spec.buildWeeks -> PlanPhaseName.PEAK
            levels[fullWeek - 1] > levels.first() -> PlanPhaseName.BUILD
            else -> PlanPhaseName.BASE
        }

    /**
     * The safe-ramp peak: [spec]'s week-B volume before away scaling, built with no effective ceiling, so only the
     * progression rule and the per-run guard bound it (SPEC AC 44, 54, 144). Read from the built weeks whether or not
     * the plan fits, so the validator can ask it of any spec. A race plan too short for a build week never rises above
     * full week 1's level, the current volume, so that is its peak; so is a Maintenance plan's, which holds there (AC 119),
     * and a Post-race plan's V_race.
     */
    fun safeRampPeak(spec: PlanSpec): Double =
        when (spec.planType) {
            PlanType.RACE, PlanType.BASE ->
                if (spec.buildWeeks == 0) {
                    spec.currentVolume
                } else {
                    layout(spec.copy(volumeCeiling = LARGEST_CEILING)).training[spec.peakWeekIndex].unscaled.volume
                }
            PlanType.MAINTENANCE, PlanType.POST_RACE -> spec.currentVolume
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
 * week's). No run falls on a [skip] day (an away day); an easy run on a [caps] day takes at most its whole units, and
 * one on a [plain] day carries no extra (a held day's).
 */
internal data class Roles(
    val long: DayOfWeek?,
    val quality: List<DayOfWeek>,
    val shakeouts: List<DayOfWeek> = emptyList(),
    val runCap: Int? = null,
    val raceWeekDays: List<DayOfWeek>? = null,
    val longCap: Int? = null,
    val skip: Set<DayOfWeek> = emptySet(),
    val caps: Map<DayOfWeek, Int> = emptyMap(),
    val plain: Set<DayOfWeek> = emptySet(),
)

/**
 * A week's runs in whole units, chosen before any is built: [sessions] on [qualityDays], the [long] run's day and
 * units (null: none) and each kept [easy] day's units. [spare] units pad the sessions, none past [runCap]. [holds]
 * when every run keeps the method minimum. [capped] units are what the held days' caps took off their easy runs.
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
)

/**
 * How a run on a held day is kept (SPEC AC 32–37, 50–52, 58): one easy run of at most [capUnits] whole units (null: no
 * cap), carrying the method's extra only when [extra]. [dated] when a dated span or return window holds the day, not
 * only its limited weekday (AC 233).
 */
private class Hold(
    val capUnits: Int?,
    val extra: Boolean,
    val dated: Boolean,
)

/**
 * A week's run days around time away and limited days: the [away] ones; those [skip]ped, away or capped under the method
 * minimum (AC 52); each other held day's cap in whole units ([caps]); those whose run carries no extra ([plain]); and
 * every day that may take no long run or session ([blocked], AC 41, 42, 50). [dated] when an away day or a [Hold.dated]
 * day is among them.
 */
private class Held(
    val away: Set<DayOfWeek>,
    val skip: Set<DayOfWeek>,
    val caps: Map<DayOfWeek, Int>,
    val plain: Set<DayOfWeek>,
    val blocked: Set<DayOfWeek>,
    val dated: Boolean,
)

/**
 * One method's part of plan construction: its quality sessions, race-week budget, rounding unit and easy step. The
 * volume curve, week skeleton, the taper before the race and race week are shared ([PlanContext]).
 */
internal interface MethodPlanBuilder {
    /** Whole amount every run is sized in, in the method's volume unit: `ProgressionRule.roundingUnit`. */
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

    /** Steps added to one easy run of full week [fullWeek] (null: the lead-in), and that run's day; null for none. */
    fun extra(
        plan: PlanContext,
        fullWeek: Int?,
    ): Pair<DayOfWeek, StepNode>? = null

    /** A Base plan's hill sprints of [reps] reps for one easy run (SPEC AC 115); null for a method without them (AC 117). */
    fun hillSprints(
        reps: Int,
        bands: MethodBands,
    ): StepNode? = null

    /** The strides one easy run of a Post-race plan's last recovery week carries (SPEC AC 126); null for a method without them. */
    fun strides(bands: MethodBands): StepNode? = null

    /** The most race week's easy runs may total, given the plan's peak, the last training week's and the race's volume. */
    fun raceWeekBudget(
        plan: PlanContext,
        peakVolume: Double,
        lastWeekVolume: Double,
        raceVolume: Double,
    ): Double

    /**
     * Whether the method's own weekly-volume shape holds; [weekVolumes] ends with race week, and the weeks at the
     * [exempt] positions, which are built around time away, are left out of it (SPEC AC 182).
     */
    fun shapeHolds(
        weekVolumes: List<Double>,
        exempt: Set<Int>,
    ): Boolean = true
}

/** Every method's long run starts at this share of its week's target and grows only to fit the easy runs under it. */
internal const val LONG_RUN_SHARE = 0.30

// Taper weeks F-2 and F-1 as shares of the peak week's volume (SPEC AC 55).
internal val TAPER_SHARES = listOf(0.88, 0.76)

// The long run plus at least one easy run, so quality days never fill a week.
private const val MIN_NON_QUALITY_RUNS = 2

// Floors land a hair under the exact quotient, so a total summed from floored parts never exceeds its budget by
// float error.
private const val FLOOR_SLACK = 1e-6

private const val HALF = 0.5

// A Base plan's hill sprints (SPEC AC 115): from full week 3, on a week of at least two easy runs besides the long run,
// 2 reps the first hill week and one more each later one, at most 6.
private const val FIRST_HILL_WEEK = 3
private const val MIN_HILL_EASY_RUNS = 2
private const val FIRST_HILL_REPS = 2
private const val MAX_HILL_REPS = 6

// Float tolerance on volume comparisons in [PlanContext.fits].
private const val VOLUME_EPSILON = 1e-6

/** One spec's plan under construction: the shared week skeleton, taper and race week around a method's builder. */
internal class PlanContext(
    val spec: PlanSpec,
    val bands: MethodBands,
    val schedule: Schedule,
    private val builder: MethodPlanBuilder,
) {
    private val volumeUnit = spec.method.volumeUnit
    val unit = builder.roundingUnit

    /** How far a week's floored runs may fall short of its target, the tolerance rule 1 allows too. */
    val roundingLoss = ProgressionRule.roundingTolerance(volumeUnit)
    private val shakeoutUnits = ceil(spec.method.easyRunMinimum / unit - FLOOR_SLACK).toInt()

    /**
     * A training week's roles: the long run on its day and the schedule's quality sessions, both moved off the run
     * pattern's limited weekdays, whose runs every week caps (SPEC AC 58).
     */
    private val fullWeekRoles =
        if (spec.limitedWeekdays.isEmpty()) Roles(spec.longRunDay, schedule.qualityDays) else rolesAround(weekdayHeld())

    /** The plan's intent before its down weeks are placed: the away and limited stretches it is built around. */
    val intent = PlanIntent(awayStretches = spec.availability.awayStretches(), limitedStretches = spec.availability.limitedStretches())

    /** The week indexes holding a day of an away or limited stretch or a return window ([PlanIntent.heldWeekIndexes]). */
    private val heldWeeks = intent.heldWeekIndexes(spec.folderStart, spec.startDate)

    /** The return window after each away stretch (SPEC AC 30–34, 213). */
    private val returnWindows = intent.returnWindows(spec.startDate)

    /**
     * Each full week's volume as the last pass of [progressionWeeks] builds it, a down week's the week it replaced, and
     * the last training week's once tapered: what V_pre reads (AC 35).
     */
    private val builtVolumes = mutableMapOf<Int, Double>()

    /**
     * Each full week's longest run as [progressionWeeks] builds it, before down weeks replace any: what guards the runs
     * after a down week, which a plan's intent keeps for rule 1 (AC 95, 99).
     */
    val builtLongestRuns = mutableMapOf<Int, Double>()

    /** One run's share of a build rise and of the per-run guard's headroom (SPEC AC 48, 56). */
    val perSessionStep = ProgressionRule.perSessionStep(volumeUnit, bands.e.fastSecPerMi)

    /**
     * The progression rule's unguarded levels for every full week, from the spec's basis (SPEC AC 144, 150), or the
     * current volume for each when the plan holds there ([PlanType.rises], AC 119); the build reads weeks 1..B, and a
     * plan's intent keeps them all for rule 1 (AC 218).
     */
    val levels: List<Double> =
        if (spec.planType.rises) {
            ProgressionRule.levels(spec.currentVolume, spec.basis.regainVolume, spec.runsPerWeek, perSessionStep, spec.fullWeeks)
        } else {
            List(spec.fullWeeks) { spec.currentVolume }
        }

    private val baselineRun =
        ProgressionRule.baselineRun(
            spec.recentLongestRun,
            spec.currentVolume,
            spec.runsPerWeek,
            floor = spec.currentVolumeEdited,
            roundingStep = ProgressionRule.volumeStep(volumeUnit),
            minimumRun = spec.method.easyRunMinimum,
        )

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
    ): Double = minOf(spec.volumeCeiling, levels[fullWeek - 1], spec.runsPerWeek * perRunLimit(previousRuns))

    /**
     * The [leadIn] week, if any, then full weeks 1..B at their [target]s, so week B peaks (SPEC AC 51, 53), then, in a
     * plan with a race, the taper weeks at [TAPER_SHARES] of that peak (AC 55), each also a unit under the week before.
     * Every full week's runs keep [perRunLimit] of the full weeks before it. Build weeks whose rounding lands them above
     * what the plan's shape lets them be ([aboveShape]) are built again under it, in another pass from week 1, until none
     * is: every later week is then guarded by the runs the weeks before it end with (AC 56), and V_pre reads the weeks as
     * they end (AC 35). A pass's caps only fall, so the passes end. Then each of the [DownWeeks.placed] weeks, sized from
     * the week before it, replaces its week; one too small for a down week stays as built, its flag false (AC 96, 97).
     * The guard of every later week is read from the weeks as built without down weeks, the week a down week replaced
     * included, so every other week is exactly as with down weeks Off (SPEC AC 95, 99). Each week is built, and the peak
     * and taper sized, before its away days [scaled] it (AC 29, 44). A Base plan ends at its last build week (AC 111); a
     * Maintenance plan's build weeks hold at its flat level (AC 118, 119).
     */
    private fun progressionWeeks(): List<Week> {
        val runs = mutableListOf<Double>()

        fun next(
            index: Int,
            target: Double,
        ) = scaled(weekUnder(index, target, perRunLimit(runs))).also { built ->
            runs += built.workouts.map { it.volume }
            builtVolumes[index] = built.volume
            built.workouts.maxOfOrNull { it.volume }?.let { builtLongestRuns[index] = it }
        }

        // Full weeks 1..B from no earlier run, each week in [under] at most its volume there; a pass replaces the
        // figures the last one left.
        fun buildWeeks(under: Map<Int, Double>): List<Week> {
            runs.clear()
            builtVolumes.clear()
            builtLongestRuns.clear()
            return (1..spec.buildWeeks).map { fullWeek ->
                val index = spec.weekIndex(fullWeek)
                next(index, minOf(target(fullWeek, runs), under[index] ?: Double.POSITIVE_INFINITY))
            }
        }
        var under = emptyMap<Int, Double>()
        var build = buildWeeks(under)
        while (true) {
            val next = under + aboveShape(build)
            // A week whose sessions alone pass its cap cannot come under it, and keeps the last pass.
            if (next == under) break
            under = next
            build = buildWeeks(under)
        }
        val peak = build.last()
        // build holds full weeks 1..B in order; a candidate is never full week 1, so its week before is in it.
        val downWeeks =
            DownWeeks.placed(spec, heldWeeks) { previous ->
                val week = build[previous - 1]
                DownWeeks.size(week.volume, week.workouts.firstOrNull { it.kind == WorkoutKind.LONG }?.volume, unit, shakeoutUnits)
            }
        val ramp =
            build.map { week ->
                spec.fullWeekOf(week.index)?.let(downWeeks::get)?.let { downWeek(week.index, week.runLimit, it) } ?: week
            }
        if (!spec.planType.hasRace) return listOfNotNull(leadIn(build.first())) + ramp
        val taper =
            TAPER_SHARES
                .runningFold(peak) { previous, share ->
                    next(previous.index + 1, minOf(share * peak.unscaled.volume, previous.unscaled.volume - unit))
                }.drop(1)
        return listOfNotNull(leadIn(build.first())) + ramp + taper
    }

    /**
     * The weeks of [build], full weeks 1..B as a pass built them, above what the plan's volume shape lets them be, each
     * with the volume it may take, each read as built before its away days scaled it (AC 29): in a race plan every week
     * above the peak, week B (SPEC AC 53, 182); in a Base plan every week above the least week after it, so its weeks
     * never fall and the last is the largest, those holding no away, limited or return-window day among them (AC 112);
     * none in a Maintenance plan, held at its flat target (AC 119), or a Post-race plan, which builds no week.
     */
    private fun aboveShape(build: List<Week>): Map<Int, Double> =
        when (spec.planType) {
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

    /** Whether [date] holds no run: an away day other than race day, as the race is exempt (SPEC AC 25, 208). */
    private fun away(date: LocalDate): Boolean =
        date != spec.raceDate && spec.availability.at(date).availability == Availability.UNAVAILABLE

    /**
     * How a run on [date] is held, or null when it is not (SPEC AC 32–37, 50–52, 58): on a limited day, a weekday-limited
     * date or a return-window day it is one easy run, capped by the smallest of the day's limited caps
     * ([Availabilities.capVolume], AC 13) and its windows' [GradedReturn.cap]s (AC 37); only in a thirds window's last
     * third, and on no limited day, does it keep the method's extra (AC 34). Race day and away days are not held: the
     * race is exempt (AC 208) and an away day holds nothing.
     */
    private fun hold(date: LocalDate): Hold? {
        val day = spec.availability.at(date)
        if (date == spec.raceDate || day.availability == Availability.UNAVAILABLE) return null
        val datedLimited = day.availability == Availability.LIMITED
        val limited = datedLimited || date.dayOfWeek in spec.limitedWeekdays
        val windows = returnWindows.filter { it.covers(date) }
        if (!limited && windows.isEmpty()) return null
        val caps =
            listOfNotNull(day.capSec, spec.limitedWeekdays[date.dayOfWeek]).map(::capUnits) +
                windows.mapNotNull { GradedReturn.cap(it, date, vPre(it), spec.runsPerWeek, volumeUnit)?.let(::wholeUnits) }
        return Hold(
            caps.minOrNull(),
            extra = !limited && windows.all { GradedReturn.stridesAllowed(it, date) },
            dated = datedLimited || windows.isNotEmpty(),
        )
    }

    /** A limited day's [capSec] in whole units (SPEC AC 51). */
    private fun capUnits(capSec: Int): Int = wholeUnits(Availabilities.capVolume(capSec, volumeUnit, bands.e.slowSecPerMi))

    /** A volume its rule already floored to the unit (AC 33, 51, 124) in whole units, with no second floor to lose one. */
    private fun wholeUnits(floored: Double): Int = (floored / unit).roundToInt()

    /**
     * The volume [window]'s caps are shares of, V_pre (SPEC AC 35): that of the last full week ending before its stretch
     * that holds no away, limited or return-window day, as the plan ends with it; a down week stands for the week it
     * replaced, as it does for the per-run guard (the week with down weeks Off). The plan's current volume when there is
     * none.
     */
    private fun vPre(window: ReturnWindow): Double {
        val before = weekIndexFrom(spec.folderStart, window.stretch.first)
        return builtVolumes.filterKeys { it < before && it !in heldWeeks }.maxByOrNull { it.key }?.value ?: spec.currentVolume
    }

    /** Week [index]'s [days] around time away and limited days ([Held]). */
    private fun held(
        index: Int,
        days: List<DayOfWeek> = schedule.runDays,
    ): Held =
        held(
            days.filter { away(dateIn(index, it)) }.toSet(),
            days.mapNotNull { day -> hold(dateIn(index, day))?.let { day to it } }.toMap(),
        )

    /** The run pattern's limited weekdays as every week holds them, before any dated span or window (SPEC AC 58). */
    private fun weekdayHeld(): Held =
        held(
            emptySet(),
            schedule.runDays
                .filter { it in spec.limitedWeekdays }
                .associateWith { Hold(spec.limitedWeekdays[it]?.let(::capUnits), extra = false, dated = false) },
        )

    private fun held(
        away: Set<DayOfWeek>,
        holds: Map<DayOfWeek, Hold>,
    ): Held {
        val tooShort = holds.filterValues { hold -> hold.capUnits?.let { it < shakeoutUnits } == true }.keys
        return Held(
            away = away,
            skip = away + tooShort,
            caps = (holds - tooShort).mapNotNull { (day, hold) -> hold.capUnits?.let { day to it } }.toMap(),
            plain = holds.filterValues { !it.extra }.keys,
            blocked = away + holds.keys,
            dated = away.isNotEmpty() || holds.values.any { it.dated },
        )
    }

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
        if (limitUnits(target) < MIN_NON_QUALITY_RUNS * shakeoutUnits) {
            return Roles(long = null, quality = emptyList(), skip = held.skip, caps = held.caps, plain = held.plain)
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
                .minWithOrNull(compareBy({ abs(it.value - spec.longRunDay.value) }, { it.value }))
                ?.takeIf { runDays.size >= MIN_NON_QUALITY_RUNS }
        val quality = qualityOn(open - setOfNotNull(long), runDays.size, long)
        return Roles(long, quality, skip = held.skip, caps = held.caps, plain = held.plain)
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
    private fun scaledTarget(unscaled: Week): Double {
        val runDays = schedule.runDays.size
        return unscaled.volume * (runDays - held(unscaled.index).away.size) / runDays
    }

    /**
     * [unscaled], a full week built as if it had no away or held day, with its away run days dropped and its held ones
     * capped: rebuilt at its [scaledTarget] under the same per-run guard (SPEC AC 29, 39, 53), on [rolesFor] its days.
     * [unscaled] itself when none of its run days is away or held.
     */
    private fun scaled(unscaled: Week): Week {
        if (!held(unscaled.index).dated) return unscaled
        val target = scaledTarget(unscaled)
        val roles = rolesFor(unscaled.index, target)
        val built = keepingMinimum(roles) { weekUnder(unscaled.index, target, unscaled.runLimit, it) }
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
     * session, its long run capped at [DownWeeks.Size.longCapUnits].
     */
    private fun downWeek(
        index: Int,
        runLimit: Double?,
        size: DownWeeks.Size,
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
     * start weekday (AC 135). A run on an away day is then dropped (AC 212), and one on a held day held ([heldRun]).
     * When [week1], full week 1 as built before its away days, lands more than the rounding loss under its target (its
     * limited weekdays' caps hold it under the long-run share), its volume stands for the target, so the lead-in stays
     * under every full week (AC 182).
     */
    private fun leadIn(week1: Week): Week? {
        if (spec.leadInWeeks == 0) return null
        val roles = Roles(spec.longRunDay.takeIf { started(0, it) }, quality = emptyList(), runCap = limitUnits(perRunLimit(emptyList())))
        val week1Target = target(1, emptyList()).let { if (week1.unscaled.volume < it - roundingLoss) week1.unscaled.volume else it }
        val prorated = { runs: Int -> week1Target * runs / spec.runsPerWeek }
        val week =
            leadInKeeping(roles, prorated).takeIf { it.workouts.isNotEmpty() }
                // Half a unit over the whole units, so the week's floor keeps every one of them.
                ?: leadInKeeping(roles) { runs -> (floor(prorated(runs) / unit + FLOOR_SLACK) + HALF) * unit }
        // An away day drops its run and a held day holds its own; no other run changes (SPEC AC 212).
        return Week(week.index, week.workouts.filterNot { away(it.date) }.mapNotNull(::heldRun), week.qualityDays, week.runLimit)
    }

    /** [draft] on a held day as one easy run of its volume within its cap, none under the method minimum; else [draft]. */
    private fun heldRun(draft: Draft): Draft? {
        val hold = hold(draft.date) ?: return draft
        val units = minOf(limitUnits(draft.volume), hold.capUnits ?: Int.MAX_VALUE)
        if (units < shakeoutUnits) return null
        return draft(draft.date, WorkoutKind.EASY, listOf(builder.easy(units, bands)), builder.easyNote)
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
    ): Boolean = !dateIn(weekIndex, day).isBefore(spec.startDate)

    /** Whole units a run may take under [runLimit], kept from dropping one by float error. */
    private fun limitUnits(runLimit: Double): Int = limitUnits(runLimit, unit)

    /**
     * The plan's weeks: a race plan's training weeks, the taper applied to the last of them, then race week
     * ([raceLayout]); a Base plan's, its easy runs carrying its hill sprints ([withHillSprints]); a Maintenance plan's;
     * a Post-race plan's [recoveryWeeks].
     */
    fun layout(): Layout =
        when (spec.planType) {
            PlanType.RACE -> raceLayout(progressionWeeks(), checkNotNull(spec.raceDate) { "A validated race plan has its race date" })
            PlanType.BASE -> Layout(this, withHillSprints(progressionWeeks()), emptyList())
            PlanType.MAINTENANCE -> Layout(this, progressionWeeks(), emptyList())
            PlanType.POST_RACE -> Layout(this, recoveryWeeks(checkNotNull(spec.postRace)), emptyList())
        }

    /** A race plan's training [weeks], the taper applied to the last of them, then race week with the race on [raceDate]. */
    private fun raceLayout(
        weeks: List<Week>,
        raceDate: LocalDate,
    ): Layout {
        val training = weeks.dropLast(1) + taper(weeks.last(), raceDate)
        val last = training.last()
        builtVolumes[last.index] = last.volume
        val raceStep = LeafStep(StepLabels.RACE, null, spec.raceDistanceM, DistanceUnit.KM, raceBand(), StepIntensity.INTERVAL)
        val race = draft(raceDate, WorkoutKind.RACE, listOf(raceStep), null)
        val budget = builder.raceWeekBudget(this, weeks[spec.peakWeekIndex].unscaled.volume, last.volume, race.volume)
        // No run longer than the last week's longest, so race week reaches its share (AC 55) without lengthening one.
        val runCap = floorUnits((last.workouts.maxOfOrNull { it.volume } ?: 0.0) + FLOOR_SLACK * unit, unit)

        // Race week's easy days share the budget as a training week's do: as many as keep the method minimum each.
        fun raceWeekRuns(
            budget: Double,
            days: List<DayOfWeek>,
            caps: Map<DayOfWeek, Int> = emptyMap(),
        ): List<Pair<DayOfWeek, Int>> {
            val roles = Roles(long = null, quality = emptyList(), runCap = runCap, raceWeekDays = days, caps = caps)
            val runs = shape(training.size, budget, budget, roles, limitUnits = null, shakeoutVolume = 0.0).easy
            return if (longRunShareExceeded(last.workouts)) withinShare(runs, race.volume) else runs
        }
        val days = schedule.raceWeekEasyDays
        val runs = raceWeekRuns(budget, days)
        // Its away days drop their runs and scale the rest, and its held days cap theirs, as a training week's do; the
        // race is exempt (AC 29, 50, 208, 209).
        val held = held(training.size, days)
        val kept =
            if (held.blocked.isEmpty()) {
                runs
            } else {
                raceWeekRuns(runs.sumOf { it.second } * unit * (days.size - held.away.size) / days.size, days - held.skip, held.caps)
            }
        val raceWeek =
            kept.map { (day, units) ->
                draft(dateIn(training.size, day), WorkoutKind.EASY, listOf(builder.easy(units, bands)), builder.easyNote)
            }
        return Layout(this, training, raceWeek + race)
    }

    /**
     * A Post-race plan's weeks after [postRace] (SPEC AC 122–128). Recovery week r, days 7r − 6 to 7r after race day,
     * keeps its scheduled run days nearest its end, at most [PostRace.maxRuns]; each kept day from the start date on
     * that is no rest day holds one easy run of its [PostRace.share] of V_race over the days its week keeps, floored to
     * the unit ([GradedReturn.cap]), within the per-run guard of the full weeks before it (AC 56), and none under the
     * method minimum. Away days drop their runs and held days hold theirs, as in every plan (AC 49), and a full week
     * with k of its n run days away keeps at most n − k of n of its volume without them (AC 29). A full week of enough
     * runs to be held to the long-run share has its longest run shortened to it ([withinShare]): recovery runs are no
     * long runs, but the analysis reads such a week's longest run as one. Daniels' strides ride on the last run of the
     * last 7 recovery days that can carry them and keep its week within the share (AC 126).
     */
    private fun recoveryWeeks(postRace: PostRaceInput): List<Week> {
        val distance = postRace.raceDistanceM
        val vRace = checkNotNull(postRace.vRace) { "A validated Post-race spec has its V_race" }
        val formula =
            (1..PostRace.recoveryDays(distance) / DAYS_PER_WEEK)
                .flatMap { r ->
                    val scheduled =
                        (DAYS_PER_WEEK * (r - 1) + 1..DAYS_PER_WEEK * r)
                            .map { it to postRace.raceDate.plusDays(it.toLong()) }
                            .filter { (_, date) -> date.dayOfWeek in schedule.runDays }
                    val kept = scheduled.takeLast(PostRace.maxRuns(distance, r) ?: scheduled.size)
                    kept.mapNotNull { (day, date) ->
                        val share = PostRace.share(distance, day)?.takeIf { date >= spec.startDate } ?: return@mapNotNull null
                        date to wholeUnits(GradedReturn.cap(share, vRace, kept.size, volumeUnit))
                    }
                }.toMap()
        val runDays = schedule.runDays.size
        val earlier = mutableListOf<Double>()
        val weeks =
            (0 until spec.weeks).map { index ->
                val limit = limitUnits(perRunLimit(earlier))
                val full = index >= spec.leadInWeeks
                val capped =
                    formula
                        .filterKeys { weekIndexFrom(spec.folderStart, it) == index }
                        .map { (date, units) -> date to minOf(units, limit, hold(date)?.capUnits ?: units) }
                        .filter { it.second >= shakeoutUnits }
                val awayDays = schedule.runDays.count { away(dateIn(index, it)) }
                val kept = capped.filterNot { away(it.first) }
                val runs =
                    when {
                        !full -> kept
                        awayDays == 0 -> recoveryShare(kept)
                        else -> {
                            val bound = recoveryShare(capped).sumOf { it.second }.toDouble() * (runDays - awayDays) / runDays
                            recoveryShare(scaledUnder(kept, bound))
                        }
                    }
                if (full) {
                    earlier += runs.map { it.second * unit }
                    builtVolumes[index] = runs.sumOf { it.second } * unit
                }
                runs
            }
        val strides = builder.strides(bands)
        val stridesOn =
            strides?.let { step ->
                val lastWeek = PostRace.lastRecoveryDay(postRace.raceDate, distance).minusDays(DAYS_PER_WEEK - 1L)
                val withStrides = { index: Int, on: LocalDate ->
                    weeks[index].map { (date, units) -> recoveryRun(date, units, step.takeIf { date == on }) }
                }
                weeks
                    .flatMapIndexed { index, runs -> runs.map { (date, units) -> Triple(index, date, units) } }
                    .lastOrNull { (index, date, units) ->
                        date >= lastWeek &&
                            hold(date)?.extra != false &&
                            units - unitsOf(step) >= shakeoutUnits &&
                            keepsRecoveryShare(index, withStrides(index, date))
                    }?.second
            }
        return weeks.mapIndexed { index, runs ->
            Week(index, runs.map { (date, units) -> recoveryRun(date, units, strides.takeIf { date == stridesOn }) }, emptyList(), null)
        }
    }

    /** A recovery run of [units] on [date], [strides] riding inside it when set. */
    private fun recoveryRun(
        date: LocalDate,
        units: Int,
        strides: StepNode?,
    ): Draft {
        val easy = builder.easy(units - (strides?.let(::unitsOf) ?: 0), bands)
        return draft(date, WorkoutKind.EASY, listOfNotNull(easy, strides), builder.easyNote)
    }

    /** A full recovery week's [runs] (date, units), its longest shortened to the long-run share when the week is held to it. */
    private fun recoveryShare(runs: List<Pair<LocalDate, Int>>): List<Pair<LocalDate, Int>> {
        if (!spec.method.longRunShareBinds(runs.size)) return runs
        val byDay = runs.associate { it.first.dayOfWeek to it.first }
        return withinShare(runs.map { it.first.dayOfWeek to it.second }, 0.0).map { (day, units) -> byDay.getValue(day) to units }
    }

    /** Whether week [index]'s [drafts] keep the long-run share the analysis holds a full week of enough runs to. */
    private fun keepsRecoveryShare(
        index: Int,
        drafts: List<Draft>,
    ): Boolean {
        val volumes = drafts.map { it.volume }
        return index < spec.leadInWeeks ||
            !spec.method.longRunShareBinds(volumes.size) ||
            spec.method.longRunPassesShare(volumes.max(), volumes)
    }

    /** [runs] (date, units) each scaled by the same factor to total at most [bound], any then under the method minimum dropped. */
    private fun scaledUnder(
        runs: List<Pair<LocalDate, Int>>,
        bound: Double,
    ): List<Pair<LocalDate, Int>> {
        val total = runs.sumOf { it.second }
        if (total <= bound) return runs
        return runs.map { (date, units) -> date to floorUnits(units * bound / total, 1.0) }.filter { it.second >= shakeoutUnits }
    }

    /**
     * Race week's [runs] (day, units, in weekday order) shortened, longest first, until the longest keeps the long-run
     * share of race week with the race's [raceVolume]: the taper week took AC 61's exception, so race week may not take
     * a second. A run that would drop under the method minimum is dropped instead, the one furthest from the race
     * first, so race week keeps the days nearest the race as its budget trim does. A recovery week, of enough runs to be
     * held to the share and no race, is shortened the same way ([recoveryShare]).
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

    /** Whether every easy and long run among [drafts] keeps the method minimum, any extra it carries aside. */
    private fun keepsMinimum(drafts: List<Draft>): Boolean =
        drafts
            .filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }
            .all { volumeOf(it.steps.take(1), volumeUnit) >= spec.method.easyRunMinimum - VOLUME_EPSILON }

    /** Whether a week's longest easy or long run passes the method's long-run share of the week (AC 61). */
    private fun longRunShareExceeded(workouts: List<Draft>): Boolean {
        val longest =
            workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.maxOfOrNull { it.volume } ?: return false
        return !spec.method.longRunPassesShare(longest, workouts.map { it.volume })
    }

    private fun raceBand() = spec.method.raceBand(spec.anchorVdot, spec.raceDistanceM)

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
        val limitUnits = runLimit?.let(::limitUnits)
        val shakeouts =
            roles.shakeouts.map {
                draft(dateIn(index, it), WorkoutKind.EASY, listOf(builder.easy(shakeoutUnits, bands)), builder.easyNote)
            }
        val shakeoutVolume = shakeouts.sumOf { it.volume }
        var t = target
        var kept: Week? = null
        while (true) {
            var shape = shape(index, t, t, roles, limitUnits, shakeoutVolume)
            // Its sessions are sized for what the week keeps once its caps take their part, so they keep their caps of it.
            var sized = t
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
            if (shape.holds) kept = week
            t = floorUnits(structured, unit) * unit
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
        val shareCap =
            roles.runCap ?: floorUnits(spec.method.longRunMaxShare * (target + shakeoutVolume - roundingLoss), unit).coerceAtLeast(0)
        val longDays = setOfNotNull(roles.long)
        val minEasy = if (roles.long != null && spec.fullWeekOf(index) != null) MIN_NON_QUALITY_RUNS - 1 else 0
        // Every session count that fits its caps, most first; none leaves an easy-only week.
        val sessionCounts =
            (roles.quality.size downTo 1).asSequence().mapNotNull { sessionsWithin(index, it, sessionTarget, limitUnits) } +
                sequenceOf(emptyList())
        var first: Shape? = null
        for (sessions in sessionCounts) {
            val qualityDays = pickSpaced(roles.quality, sessions.size, longDays)
            val scheduled =
                roles.raceWeekDays
                    ?: (schedule.runDays - longDays - qualityDays.toSet() - roles.shakeouts.toSet() - roles.skip).filter {
                        started(index, it)
                    }
            val available = floorUnits(target - sessions.sumOf { volumeOf(it, volumeUnit) }, unit).coerceAtLeast(0)
            for (easyCount in scheduled.size downTo minOf(minEasy, scheduled.size)) {
                val runs = longDays.size + sessions.size + easyCount + roles.shakeouts.size
                // A run cap stands in for the share; without one, a week of too few runs to be held to the share splits
                // evenly instead.
                val even = roles.runCap == null && !spec.method.longRunShareBinds(runs)
                val cap = if (even) available else shareCap
                val maxRun = limitUnits?.let { minOf(cap, it) } ?: cap
                // The long run grows past its share only as far as the easy runs need to stay under it.
                val grown = maxOf(floorUnits(LONG_RUN_SHARE * target, unit), Math.ceilDiv(available, easyCount + 1))
                val long = roles.long?.let { minOf(maxRun, roles.longCap ?: maxRun, if (even) available / (easyCount + 1) else grown) }
                val runCap = long ?: maxRun
                val easyDays =
                    roles.raceWeekDays?.takeLast(easyCount)
                        ?: pickSpaced(scheduled, easyCount, longDays + qualityDays + roles.shakeouts)
                val shares = distribute((available - (long ?: 0)).coerceAtLeast(0), easyCount).map { minOf(it, runCap) }
                // A held day's run takes no more than its cap (SPEC AC 33, 34, 50).
                val easyUnits = easyDays.zip(shares) { day, units -> minOf(units, roles.caps[day] ?: units) }
                val holds = (long == null || long >= shakeoutUnits) && easyUnits.all { it >= shakeoutUnits }
                if (!holds && first != null) continue
                // What capped easy runs cannot carry lengthens the sessions' warm-up and cool-down, each session still no
                // longer than the long run; the rest is left unplanned.
                val spare = available - (long ?: 0) - easyUnits.sum()
                val shape =
                    Shape(
                        sessions,
                        qualityDays,
                        roles.long?.let { it to checkNotNull(long) },
                        easyDays.zip(easyUnits),
                        spare,
                        runCap,
                        holds,
                        capped = shares.sum() - easyUnits.sum(),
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
     * carries none: the extra would leave its easy run under the long run and fail the even split (AC 39).
     */
    private fun build(
        index: Int,
        shape: Shape,
        shakeouts: List<Draft>,
        runLimit: Double?,
        roles: Roles,
    ): Week {
        val extra = builder.extra(this, spec.fullWeekOf(index))?.takeIf { schedule.runDays.size - roles.skip.size > MIN_NON_QUALITY_RUNS }
        val extraUnits = extra?.let { unitsOf(it.second) } ?: 0
        val extraDay =
            extra?.first?.takeIf { day ->
                day !in roles.plain && shape.easy.any { (d, units) -> d == day && units - extraUnits >= shakeoutUnits }
            }
        val padded =
            shape.sessions.zip(distribute(shape.spare, shape.sessions.size)) { steps, units ->
                padded(steps, minOf(units, floorUnits(shape.runCap * unit - volumeOf(steps, volumeUnit), unit).coerceAtLeast(0)))
            }
        val long =
            shape.long?.let { (day, units) ->
                draft(
                    dateIn(index, day),
                    WorkoutKind.LONG,
                    listOf(builder.easy(units, bands).copy(label = StepLabels.LONG)),
                    builder.easyNote,
                )
            }
        val workouts =
            listOfNotNull(long) +
                shape.qualityDays.zip(padded) { day, steps -> draft(dateIn(index, day), WorkoutKind.QUALITY, steps, null) } +
                shape.easy.map { (day, units) ->
                    val steps =
                        if (extra != null && day == extraDay) {
                            listOf(builder.easy(units - extraUnits, bands), extra.second)
                        } else {
                            listOf(builder.easy(units, bands))
                        }
                    draft(dateIn(index, day), WorkoutKind.EASY, steps, builder.easyNote)
                } + shakeouts
        return Week(index, workouts.sortedBy { it.date }, shape.qualityDays, runLimit)
    }

    /** The whole units [step] takes out of the run it rides in. */
    private fun unitsOf(step: StepNode): Int = ceil(volumeOf(listOf(step), volumeUnit) / unit - FLOOR_SLACK).toInt()

    /** Whether a Base plan's full week [fullWeek] holds a session: from week ⌊N/2⌋ on, every other week (SPEC AC 116). */
    fun baseQualityWeek(fullWeek: Int): Boolean {
        val first = spec.buildWeeks / 2
        return fullWeek >= first && (fullWeek - first) % 2 == 0
    }

    /**
     * A Base plan's [weeks] with hill sprints on a second easy run from full week [FIRST_HILL_WEEK] (SPEC AC 115): a
     * plain easy run on a day not held, spread furthest from the week's other runs, [FIRST_HILL_REPS] reps the first hill
     * week and one more each later one, at most [MAX_HILL_REPS]. The reps ride inside the run's volume, as strides do. A
     * down week, a week without two easy runs besides the long run, and one whose run cannot carry them at the method
     * minimum carry none, and the next hill week continues the count.
     */
    private fun withHillSprints(weeks: List<Week>): List<Week> {
        var hillWeeks = 0
        return weeks.map { week ->
            val fullWeek = spec.fullWeekOf(week.index)
            val easy = week.workouts.filter { it.kind == WorkoutKind.EASY }
            val plain = easy.filter { it.steps.size == 1 && hold(it.date) == null }
            if (fullWeek == null || fullWeek < FIRST_HILL_WEEK || week.downWeek || easy.size < MIN_HILL_EASY_RUNS || plain.isEmpty()) {
                return@map week
            }
            val hills = builder.hillSprints(minOf(FIRST_HILL_REPS + hillWeeks, MAX_HILL_REPS), bands) ?: return@map week
            val others = (week.workouts - plain.toSet()).map { it.date.dayOfWeek }.toSet()
            val day = pickSpaced(plain.map { it.date.dayOfWeek }, 1, others).single()
            val run = plain.single { it.date.dayOfWeek == day }
            val units = limitUnits(run.volume) - unitsOf(hills)
            val withHills =
                week.workouts.map {
                    if (it === run) draft(run.date, WorkoutKind.EASY, listOf(builder.easy(units, bands), hills), builder.easyNote) else it
                }
            // The reps ride inside the run's whole units, so a week they would take past the long-run share carries none.
            if (units < shakeoutUnits || longRunShareExceeded(withHills)) return@map week
            hillWeeks++
            Week(week.index, withHills, week.qualityDays, week.runLimit, week.downWeek, beforeAway = week.unscaled)
        }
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
    fun guardedLongestRun(planned: Week): Double? {
        // The guard shortens the week as built, before its away days scale it.
        val week = planned.unscaled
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
     * A week its away days scaled tapers on its own roles, its long run and sessions moved off its away days (AC 45),
     * and is held to its share of the week tapered as if it had none, as every scaled week is (AC 29).
     */
    private fun taper(
        week: Week,
        raceDate: LocalDate,
    ): Week {
        val unscaled = taper(week.unscaled, fullWeekRoles, Double.POSITIVE_INFINITY, raceDate)
        if (week === week.unscaled) return unscaled
        val bound = scaledTarget(unscaled)
        return keepingMinimum(rolesFor(week.index, bound)) { taper(week, it, bound, raceDate) }
    }

    /** [week] tapered on [roles] before the race on [raceDate] as [taper] describes, in all at most [bound]. */
    private fun taper(
        week: Week,
        roles: Roles,
        bound: Double,
        raceDate: LocalDate,
    ): Week {
        fun daysBefore(day: DayOfWeek) = ChronoUnit.DAYS.between(dateIn(week.index, day), raceDate)
        val longOut = roles.long?.takeIf { daysBefore(it) < spec.method.longRunMinDaysBeforeRace }
        val qualityOut = week.qualityDays.filter { daysBefore(it) < spec.method.qualityMinDaysBeforeRace }
        val out = listOfNotNull(longOut) + qualityOut
        if (out.isEmpty()) return if (week.volume <= bound + VOLUME_EPSILON) week else weekUnder(week.index, bound, week.runLimit, roles)
        val cut = week.workouts.filter { it.date.dayOfWeek in out }.sumOf { it.volume }
        val longUnits = floorUnits(week.workouts.filter { it.kind == WorkoutKind.LONG }.sumOf { it.volume } + FLOOR_SLACK * unit, unit)
        val taperRoles =
            roles.copy(
                long = roles.long.takeIf { it != longOut },
                quality = roles.quality - qualityOut.toSet(),
                shakeouts = out,
                runCap = longUnits,
            )
        // The shakeouts sit outside the target, so the bound leaves room for them.
        val shakeouts = out.size * volumeOf(listOf(builder.easy(shakeoutUnits, bands)), volumeUnit)
        return week(week.index, minOf(week.volume - cut, bound - shakeouts), taperRoles, week.runLimit)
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
     * Whether [training] and [raceWeek] keep the plan's invariants: every run keeps the method minimum, no week passes
     * the ceiling, the longest easy or long run passes the long-run share in no more than the allowed, non-consecutive
     * full weeks (AC 61, 134), and the method's shape holds over the full weeks, the weeks built around time away
     * ([PlanIntent.heldWeekIndexes]) left out of the share and shape checks they cannot keep (AC 39, 182).
     */
    fun fits(
        training: List<Week>,
        raceWeek: List<Draft>,
    ): Boolean {
        val method = spec.method
        // A race longer than the athlete's current week is left out where rules 1 and 5 leave it out.
        val volumes =
            training.map { it.volume } +
                raceWeek
                    .filterNot { it.kind == WorkoutKind.RACE && ProgressionRule.raceLeftOutOfVolume(it.volume, spec.currentVolume) }
                    .sumOf { it.volume }
        // Full-week positions of the weeks built around time away, race week included.
        val away = heldWeeks.filter { it >= spec.leadInWeeks }.map { it - spec.leadInWeeks }.toSet()
        val exceptions =
            (
                training.drop(spec.leadInWeeks).map { it.workouts } +
                    listOf(
                        raceWeek,
                    )
            ).withIndex()
                // A week without a long run takes no share check: one its away days left without one (AC 39), one its
                // limited weekdays leave too few run days for one (AC 40, 58), and every recovery week (AC 126), which
                // [recoveryWeeks] holds to the share the analysis reads it by.
                .filterNot { (i, workouts) ->
                    val recovery =
                        when (spec.planType) {
                            PlanType.POST_RACE -> true
                            PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE -> false
                        }
                    (i in away || fullWeekRoles.long == null || recovery) && workouts.none { it.kind == WorkoutKind.LONG }
                }.filter { longRunShareExceeded(it.value) }
                .map { it.index }
        return keepsMinimum(training.flatMap { it.workouts } + raceWeek) &&
            volumes.all { it <= spec.volumeCeiling + VOLUME_EPSILON } &&
            exceptions.size <= method.longRunExceptionAllowance &&
            exceptions.zipWithNext().none { (a, b) -> b == a + 1 } &&
            when (spec.planType) {
                PlanType.RACE -> builder.shapeHolds(volumes.drop(spec.leadInWeeks), away)
                PlanType.BASE -> baseShapeHolds(training)
                PlanType.MAINTENANCE, PlanType.POST_RACE -> true
            }
    }

    /**
     * AC 112 on a Base plan's [training] weeks: among the full weeks that are no down week and hold no away, limited or
     * return-window day, the volume never falls from one week to the next, and the last is the largest. A hill-sprint
     * run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
     */
    private fun baseShapeHolds(training: List<Week>): Boolean {
        val clean = training.drop(spec.leadInWeeks).filter { !it.downWeek && it.index !in heldWeeks }
        val volume = { week: Week -> week.unscaled.volume }
        val last = clean.lastOrNull() ?: return true
        return clean.zipWithNext().none { (a, b) -> b.index == a.index + 1 && volume(b) < volume(a) - VOLUME_EPSILON } &&
            clean.all { volume(it) <= volume(last) + VOLUME_EPSILON }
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
    val qualityCount =
        minOf(
            spec.planType.sessionsPerWeek(spec.method.maxQualitySessionsPerWeek(spec.runsPerWeek)),
            spec.runsPerWeek - MIN_NON_QUALITY_RUNS,
        )
    // The race itself is exempt from unavailability; the runs before it are not. A plan without a race has no race week.
    val raceWeekEasyDays =
        spec.raceDate?.dayOfWeek?.let { raceDay ->
            val beforeRace = available.filter { it < raceDay }
            pickSpaced(beforeRace, minOf(spec.runsPerWeek - 1, beforeRace.size), setOf(raceDay))
        }
    return Schedule(
        runDays = (otherRunDays + spec.longRunDay).sorted(),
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
): List<DayOfWeek> = combinations(candidates, count).maxWith(compareBy(GAPS_ORDER) { gaps(it + fixed) }).sorted()

private val GAPS_ORDER = Comparator<List<Int>> { a, b -> a.zip(b).map { (x, y) -> x.compareTo(y) }.firstOrNull { it != 0 } ?: 0 }

/** Days between consecutive [days] round the week, smallest first. */
private fun gaps(days: Collection<DayOfWeek>): List<Int> {
    // A lead-in with neither a long run nor a session may keep none of its easy days.
    if (days.isEmpty()) return emptyList()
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

/** Whole [unit]s a run may take under [limit], kept from dropping one by float error. */
internal fun limitUnits(
    limit: Double,
    unit: Double,
): Int = floorUnits(limit + FLOOR_SLACK * unit, unit)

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
