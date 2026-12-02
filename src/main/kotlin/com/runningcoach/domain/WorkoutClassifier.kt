package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.abs

/** A workout read back from a plan folder; [day] is its offset from the folder start, [doc] null when unparsed. */
data class PlanWorkout(
    val id: Long,
    val folderId: Long,
    val day: Int,
    val name: String,
    val description: String?,
    val doc: WorkoutDoc?,
)

/** A plan folder; [startDate] is null when intervals.icu stores none. */
data class FolderSnapshot(
    val id: Long,
    val name: String,
    val startDate: LocalDate?,
)

/**
 * A dated workout with its kind and per-zone volume. [volume] is in the plan method's unit; [zoneDistanceM] and
 * [zoneTimeSec] hold only the zones the workout has leaves in.
 */
data class ClassifiedWorkout(
    val workout: PlanWorkout,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val zoneDistanceM: Map<Zone, Double>,
    val zoneTimeSec: Map<Zone, Double>,
    val volume: Double,
    val hasHillSprints: Boolean,
    val hasStrides: Boolean,
    val fullyEncodable: Boolean,
)

/** A folder's workouts classified under [method], in folder order; week 0 starts on the folder start date. */
data class AnalysedPlan(
    val folder: FolderSnapshot,
    val method: TrainingMethod,
    val bands: MethodBands?,
    val workouts: List<ClassifiedWorkout>,
) {
    val weekCount: Int = (workouts.maxOfOrNull { it.weekIndex } ?: -1) + 1

    // Built once so per-week lookups across the plan stay linear in workouts, not weeks × workouts.
    private val byWeek: Map<Int, List<ClassifiedWorkout>> = workouts.groupBy { it.weekIndex }

    fun week(i: Int): List<ClassifiedWorkout> = byWeek[i].orEmpty()

    /** Week [i]'s volume in the method's unit. */
    fun weekVolume(i: Int): Double = week(i).sumOf { it.volume }
}

private val DAYS_PER_WEEK = DayOfWeek.entries.size

/**
 * Reads kinds and zones back from workout steps: the one zone source for verifier and rules engine, built to agree
 * with what the generator wrote.
 */
object WorkoutClassifier {
    // Matched as a label substring with [StepLabels.STRIDE], so `strides` and `Hill Sprints` match too.
    private const val HILL_MARKER = "hill"

    // A week needs this many runs before its largest easy run stands in for a missing long run.
    private const val FALLBACK_LONG_MIN_RUNS = 3

    private val QUALITY_ZONES = setOf(Zone.T, Zone.I, Zone.R, Zone.SUB_T)

    // Step labels that name the step's pace zone, as the generator writes them.
    private val LABELLED_ZONES =
        mapOf(
            StepLabels.EASY to Zone.E,
            StepLabels.LONG to Zone.E,
            StepLabels.WARM_UP to Zone.E,
            StepLabels.COOL_DOWN to Zone.E,
            StepLabels.JOG to Zone.E,
            StepLabels.WALK_BACK to Zone.E,
            StepLabels.T to Zone.T,
            StepLabels.I to Zone.I,
            StepLabels.R to Zone.R,
            StepLabels.SUB_T to Zone.SUB_T,
        )

    /**
     * Starts the label of the step that marks a rule 8 long-run cut as applied; the report's start date follows in
     * words, since intervals.icu would read digits in a label as an amount. The marked step stays at the E band.
     */
    const val INJURY_CUT_LABEL = "injury cut"

    // Paces are written to the whole second, so a read-back pace is within a second of the band it was written from.
    private const val PACE_MATCH_TOLERANCE_SEC = 1.0

    // Float tolerance on the share comparison, the generator's, so a long run built exactly at the share passes.
    private const val SHARE_EPSILON = 1e-6

    /**
     * [workouts] dated from [folder]'s start and classified under [method]; no workouts when the folder has no start.
     * RACE (on [raceDate], or `race` in the name or a leaf label, AC 9) wins over QUALITY (any T, I, R or sub-T leaf),
     * which wins over LONG (`long` name or leaf label), else EASY. A week of three or more runs with no LONG then
     * takes its strictly largest EASY run as LONG, so a label-less taper week still has a long run.
     */
    fun classify(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        bands: MethodBands?,
        raceDate: LocalDate?,
    ): AnalysedPlan {
        val start = folder.startDate ?: return AnalysedPlan(folder, method, bands, emptyList())
        val classified = workouts.map { classifyWorkout(it, start, method.volumeUnit, bands, raceDate) }
        val fallbackLongs =
            classified
                .groupBy { it.weekIndex }
                .values
                .filter { week -> week.size >= FALLBACK_LONG_MIN_RUNS && week.none { it.kind == WorkoutKind.LONG } }
                .mapNotNull { week -> strictlyLargestEasy(week) }
                .toSet()
        val withLongs = classified.map { if (it in fallbackLongs) it.copy(kind = WorkoutKind.LONG) else it }
        return AnalysedPlan(folder, method, bands, withLongs)
    }

    /**
     * Whether every step of [doc] can be re-encoded as written: it has steps, each with a pace and a duration or a
     * distance with its unit (the encoder cannot write a unitless distance).
     */
    fun isFullyEncodable(doc: WorkoutDoc?): Boolean {
        val leaves = doc?.leaves().orEmpty()
        return leaves.isNotEmpty() &&
            leaves.all { (it.durationSec != null || (it.distanceM != null && it.distanceUnit != null)) && it.pace != null }
    }

    /** Whether [workout]'s name or a leaf label contains `race` (case-insensitive), whatever its date. */
    fun isLabelledRace(workout: PlanWorkout): Boolean =
        workout.name.contains(StepLabels.RACE, ignoreCase = true) ||
            workout.doc
                ?.leaves()
                .orEmpty()
                .any(::isRaceLeaf)

    /** Whether [leaf]'s label contains `race` (case-insensitive). */
    fun isRaceLeaf(leaf: LeafStep): Boolean = leaf.label.orEmpty().contains(StepLabels.RACE, ignoreCase = true)

    /**
     * Whether [workout]'s paces were written from [bands]: every paced step is zoned without bands (a rest, strides or
     * hills), is a race step, or names its zone in its label (as the generator and the rules write them) and carries
     * one of that zone's bands to the second the pace text is written in. Bands from another anchor, or a paced step
     * whose zone its label does not name, fail: the step's zone could then only be guessed from the nearest band.
     */
    fun pacesMatchBands(
        workout: PlanWorkout,
        bands: MethodBands,
    ): Boolean =
        workout.doc
            ?.leaves()
            .orEmpty()
            .filter { it.pace != null }
            .all { leaf ->
                leafZone(leaf, null) != Zone.E ||
                    isRaceLeaf(leaf) ||
                    labelledZone(leaf)?.let { zone -> zoneBands(zone, bands).any { it.sameAs(checkNotNull(leaf.pace)) } } == true
            }

    private fun labelledZone(leaf: LeafStep): Zone? =
        LABELLED_ZONES.entries.firstOrNull { leaf.hasLabel(it.key) }?.value
            ?: Zone.E.takeIf { isInjuryCutMarker(leaf) }

    private fun isInjuryCutMarker(leaf: LeafStep): Boolean {
        val label = leaf.label.orEmpty().trim()
        return label.startsWith(INJURY_CUT_LABEL, ignoreCase = true)
    }

    private fun zoneBands(
        zone: Zone,
        bands: MethodBands,
    ): List<PaceBand> =
        when (zone) {
            Zone.E -> listOf(bands.e)
            Zone.T -> listOfNotNull(bands.t)
            Zone.I -> listOfNotNull(bands.i)
            Zone.R -> listOfNotNull(bands.r)
            Zone.SUB_T -> listOfNotNull(bands.subT3, bands.subT6, bands.subT10)
            else -> emptyList()
        }

    private fun PaceBand.sameAs(other: PaceBand): Boolean =
        abs(minOf(fastSecPerMi, slowSecPerMi) - minOf(other.fastSecPerMi, other.slowSecPerMi)) <= PACE_MATCH_TOLERANCE_SEC &&
            abs(maxOf(fastSecPerMi, slowSecPerMi) - maxOf(other.fastSecPerMi, other.slowSecPerMi)) <= PACE_MATCH_TOLERANCE_SEC

    /** Ascending indices of weeks with volume in which some LONG run passes the method's long-run share. */
    fun longRunShareViolations(plan: AnalysedPlan): List<Int> =
        (0 until plan.weekCount).filter { i ->
            val weekVolume = plan.weekVolume(i)
            weekVolume > 0 &&
                plan.week(i).any { it.kind == WorkoutKind.LONG && it.volume > plan.method.longRunMaxShare * weekVolume + SHARE_EPSILON }
        }

    /**
     * The [longRunShareViolations] left after the method's exceptions: up to [TrainingMethod.longRunExceptionAllowance]
     * violating weeks are exempt, taken earliest first and never next to an already exempt week.
     */
    fun flaggedLongRunWeeks(plan: AnalysedPlan): List<Int> {
        val violations = longRunShareViolations(plan)
        val exempt = mutableListOf<Int>()
        for (week in violations) {
            if (exempt.size < plan.method.longRunExceptionAllowance && exempt.none { abs(it - week) == 1 }) exempt += week
        }
        return violations - exempt.toSet()
    }

    private fun classifyWorkout(
        workout: PlanWorkout,
        start: LocalDate,
        unit: VolumeUnit,
        bands: MethodBands?,
        raceDate: LocalDate?,
    ): ClassifiedWorkout {
        val leaves = workout.doc?.leaves().orEmpty()
        val zoned = leaves.map { it to leafZone(it, bands) }
        val zones = zoned.map { it.second }.toSet()
        val date = start.plusDays(workout.day.toLong())
        val kind =
            when {
                date == raceDate || isLabelledRace(workout) -> WorkoutKind.RACE
                zones.any { it in QUALITY_ZONES } -> WorkoutKind.QUALITY
                workout.name.contains(StepLabels.LONG, ignoreCase = true) || leaves.any { it.hasLabel(StepLabels.LONG) } -> WorkoutKind.LONG
                else -> WorkoutKind.EASY
            }
        return ClassifiedWorkout(
            workout = workout,
            date = date,
            weekIndex = Math.floorDiv(workout.day, DAYS_PER_WEEK),
            kind = kind,
            zoneDistanceM = zoneVolumes(zoned, VolumeUnit.DISTANCE_M, bands),
            zoneTimeSec = zoneVolumes(zoned, VolumeUnit.TIME_SEC, bands),
            volume = leaves.sumOf { leafVolume(it, unit, bands) },
            hasHillSprints = Zone.HILL in zones,
            hasStrides = Zone.STRIDE in zones,
            fullyEncodable = isFullyEncodable(workout.doc),
        )
    }

    private fun zoneVolumes(
        zoned: List<Pair<LeafStep, Zone>>,
        unit: VolumeUnit,
        bands: MethodBands?,
    ): Map<Zone, Double> = zoned.groupBy({ it.second }, { leafVolume(it.first, unit, bands) }).mapValues { it.value.sum() }

    /** [leaf]'s volume, converting an unpaced non-rest step at the easy band (its zone, E) rather than counting 0. */
    private fun leafVolume(
        leaf: LeafStep,
        unit: VolumeUnit,
        bands: MethodBands?,
    ): Double {
        val easy = bands?.e
        val paced = if (leaf.pace == null && easy != null && leaf.intensity != StepIntensity.REST) leaf.copy(pace = easy) else leaf
        return paced.volume(unit)
    }

    private fun strictlyLargestEasy(week: List<ClassifiedWorkout>): ClassifiedWorkout? {
        val easy = week.filter { it.kind == WorkoutKind.EASY }
        val largest = easy.maxOfOrNull { it.volume } ?: return null
        return easy.singleOrNull { it.volume == largest }
    }

    /**
     * [leaf]'s zone: REST by intensity; STRIDE or HILL by a `stride`/`hill` label substring (AC 10), so strides at the
     * R band never count as R work; else the band whose midpoint is nearest the leaf's, E without bands or pace.
     */
    fun leafZone(
        leaf: LeafStep,
        bands: MethodBands?,
    ): Zone {
        val label = leaf.label.orEmpty()
        val pace = leaf.pace
        return when {
            leaf.intensity == StepIntensity.REST -> Zone.REST
            label.contains(StepLabels.STRIDE, ignoreCase = true) -> Zone.STRIDE
            label.contains(HILL_MARKER, ignoreCase = true) -> Zone.HILL
            bands == null || pace == null -> Zone.E
            else ->
                listOf(
                    bands.e to Zone.E,
                    bands.m to Zone.M,
                    bands.t to Zone.T,
                    bands.i to Zone.I,
                    bands.r to Zone.R,
                    bands.subT3 to Zone.SUB_T,
                    bands.subT6 to Zone.SUB_T,
                    bands.subT10 to Zone.SUB_T,
                ).mapNotNull { (band, zone) -> band?.let { it to zone } }
                    .minBy { (band, _) -> abs(band.midSecPerMi - pace.midSecPerMi) }
                    .second
        }
    }
}
