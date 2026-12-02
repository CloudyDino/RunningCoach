package com.runningcoach.domain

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

    fun week(i: Int): List<ClassifiedWorkout> = workouts.filter { it.weekIndex == i }

    /** Week [i]'s volume in the method's unit. */
    fun weekVolume(i: Int): Double = week(i).sumOf { it.volume }
}

/**
 * Reads kinds and zones back from workout steps: the one zone source for verifier and rules engine, built to agree
 * with what the generator wrote.
 */
object WorkoutClassifier {
    // Matched as a label substring with [StepLabels.STRIDE], so `strides` and `Hill Sprints` match too.
    private const val HILL_MARKER = "hill"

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
