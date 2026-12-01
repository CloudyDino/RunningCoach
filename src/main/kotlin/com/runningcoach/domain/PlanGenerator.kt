package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

enum class WorkoutKind { EASY, LONG, QUALITY, RACE }

/** One generated workout; [day] is its offset from the plan start and [volume] is in the method's unit. */
data class PlannedWorkout(
    val day: Int,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val phase: Phase,
    val steps: List<StepNode>,
    val name: String,
    val description: String,
    val volume: Double,
)

/** A generated plan, workouts in day order, every pace from [bands]. */
data class GeneratedPlan(
    val spec: PlanSpec,
    val bands: MethodBands,
    val workouts: List<PlannedWorkout>,
) {
    fun weekVolume(weekIndex: Int): Double = workouts.filter { it.weekIndex == weekIndex }.sumOf { it.volume }

    fun weekVolumeExcludingRace(weekIndex: Int): Double =
        workouts.filter { it.weekIndex == weekIndex && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
}

/** Weekdays every training week runs on, the quality days among them, and the race week's easy days before the race. */
internal data class Schedule(
    val runDays: List<DayOfWeek>,
    val qualityDays: List<DayOfWeek>,
    val raceWeekEasyDays: List<DayOfWeek>,
)

/** Deterministic plan generation from a validated spec; every week reads the same method bands (AC 75, 155). */
object PlanGenerator {
    fun generate(spec: PlanSpec): GeneratedPlan {
        // `R/AGENTS.md` §7: a builder refuses a plan whose start, race date and length disagree.
        require(
            spec.startDate.dayOfWeek == DayOfWeek.MONDAY && spec.weeks == PlanRequestValidator.planWeeks(spec.startDate, spec.raceDate),
        ) { "Plan start ${spec.startDate}, race ${spec.raceDate} and ${spec.weeks} weeks disagree" }
        require(spec.volumeCeiling >= minimumCeiling(spec)) { "Ceiling ${spec.volumeCeiling} is below the plan's minimum" }
        val bands = spec.method.bands(spec.anchorVdot)
        return GeneratedPlan(spec, bands, builderFor(spec.method.id).build(spec, bands, schedule(spec)).sortedBy { it.day })
    }

    /** The smallest weekly volume ceiling, in the method's unit, that [spec]'s plan can be built within. */
    fun minimumCeiling(spec: PlanSpec): Double =
        builderFor(spec.method.id).minimumCeiling(spec, spec.method.bands(spec.anchorVdot), schedule(spec))

    private fun builderFor(id: MethodId): MethodPlanBuilder =
        when (id) {
            MethodId.DANIELS -> DanielsPlanBuilder
            MethodId.SINGLES -> SinglesPlanBuilder
        }
}

/** One method's week-by-week plan construction. */
internal interface MethodPlanBuilder {
    fun build(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): List<PlannedWorkout>

    /** The smallest ceiling at which every easy run keeps the method's minimum and race week still tapers. */
    fun minimumCeiling(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
    ): Double
}

// The long run plus at least one easy run, so quality days never fill a week.
private const val MIN_NON_QUALITY_RUNS = 2

// Floors land a hair under the exact quotient, so a total summed from floored parts never exceeds its budget by
// float error.
private const val FLOOR_SLACK = 1e-6

private val DAYS_PER_WEEK = DayOfWeek.entries.size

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

/** [units] split over [count] runs as evenly as whole units allow, spare units to the earliest runs. */
internal fun distribute(
    units: Int,
    count: Int,
): List<Int> = List(count) { units / count + if (it < units % count) 1 else 0 }

/**
 * Race week's easy runs in whole [unit]s: [budget] split over [count] runs, none longer than the shortest easy run of
 * [lastWeek] so the taper never lengthens a run. Every easy run starts with its easy step.
 */
internal fun raceWeekEasyUnits(
    budget: Double,
    unit: Double,
    count: Int,
    lastWeek: List<PlannedWorkout>,
    volumeUnit: VolumeUnit,
): List<Int> {
    val shortest = lastWeek.filter { it.kind == WorkoutKind.EASY }.minOf { volumeOf(it.steps.take(1), volumeUnit) }
    return distribute(floorUnits(budget, unit), count).map { minOf(it, (shortest / unit).roundToInt()) }
}

/** The date of [day] in week [weekIndex] of the plan. */
internal fun dateIn(
    spec: PlanSpec,
    weekIndex: Int,
    day: DayOfWeek,
): LocalDate = spec.startDate.plusWeeks(weekIndex.toLong()).with(TemporalAdjusters.nextOrSame(day))

/** A workout titled, encoded and measured from [steps]; [note] is a text line above the steps. */
internal fun plannedWorkout(
    spec: PlanSpec,
    date: LocalDate,
    kind: WorkoutKind,
    phase: Phase,
    steps: List<StepNode>,
    note: String? = null,
): PlannedWorkout {
    val doc = WorkoutDoc(steps)
    val encoded = WorkoutEncoder.encode(steps)
    return PlannedWorkout(
        day = ChronoUnit.DAYS.between(spec.startDate, date).toInt(),
        date = date,
        weekIndex = ChronoUnit.WEEKS.between(spec.startDate, date).toInt(),
        kind = kind,
        phase = phase,
        steps = steps,
        name = TitleDeriver.derive(doc, null, spec.method.titleStyle),
        description = if (note == null) encoded else "$note\n\n$encoded",
        volume = volumeOf(steps, spec.method.volumeUnit),
    )
}

/** Total volume of [steps] in [unit], repeats expanded. */
internal fun volumeOf(
    steps: List<StepNode>,
    unit: VolumeUnit,
): Double = WorkoutDoc(steps).leaves().sumOf { it.volume(unit) }

/**
 * The race on the race date as one `km` step, paced by the method band nearest the VDOT race pace so the race
 * carries a pace target from the plan's own bands.
 */
internal fun raceWorkout(
    spec: PlanSpec,
    bands: MethodBands,
): PlannedWorkout {
    val racePace = Vdot.racePaceSecPerMi(spec.anchorVdot, spec.raceDistanceM)
    val pace = (bands.all() - bands.rest).minBy { abs(it.midSecPerMi - racePace) }
    val step = LeafStep(StepLabels.RACE, null, spec.raceDistanceM, DistanceUnit.KM, pace, StepIntensity.INTERVAL)
    return plannedWorkout(spec, spec.raceDate, WorkoutKind.RACE, Phase.RACE, listOf(step))
}
