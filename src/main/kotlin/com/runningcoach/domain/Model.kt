package com.runningcoach.domain

import java.time.LocalDate
import java.time.LocalDateTime

/** International mile in metres; every sec/mi pace and `mi` amount converts through this. */
const val METERS_PER_MILE = 1609.344

/** Activity types that count as running, for anchors here and for volume in analytics (SPEC "Running activity types"). */
val RUN_TYPES = setOf("Run", "TrailRun", "VirtualRun")

/** A pace target in seconds per mile; [fastSecPerMi] is the smaller number. */
data class PaceBand(
    val fastSecPerMi: Double,
    val slowSecPerMi: Double,
)

/** Training zone a step belongs to; STRIDE and HILL are untimed neuromuscular work, REST is recovery. */
enum class Zone { E, M, T, I, R, SUB_T, STRIDE, HILL, REST }

/** Step intensity as intervals.icu spells it after `intensity=`. */
enum class StepIntensity(
    val wire: String,
) {
    WARMUP("warmup"),
    ACTIVE("active"),
    INTERVAL("interval"),
    REST("rest"),
    COOLDOWN("cooldown"),
}

/** Unit a distance step is written in. */
enum class DistanceUnit { MI, KM }

/** One node of a workout: a single step or a repeat block. */
sealed interface StepNode

/** A single workout step; a distance step carries [distanceUnit], a time step only [durationSec]. */
data class LeafStep(
    val label: String?,
    val durationSec: Int?,
    val distanceM: Double?,
    val distanceUnit: DistanceUnit?,
    val pace: PaceBand?,
    val intensity: StepIntensity,
    val zone: Zone? = null,
) : StepNode

/** [steps] performed [reps] times in order. */
data class RepeatBlock(
    val reps: Int,
    val steps: List<LeafStep>,
) : StepNode

/** A structured workout; [totalDistanceM] is intervals.icu's sum over every step, repeats included. */
data class WorkoutDoc(
    val steps: List<StepNode>,
    val totalDistanceM: Double? = null,
)

/** Every step in execution order, each repeat block's steps expanded `reps` times. */
fun WorkoutDoc.leaves(): List<LeafStep> =
    steps.flatMap { node ->
        when (node) {
            is LeafStep -> listOf(node)
            is RepeatBlock -> List(node.reps) { node.steps }.flatten()
        }
    }

/** How a method's workout titles state their volume: miles (Daniels) or minutes (Singles). */
enum class TitleStyle { DISTANCE, MINUTES }

/**
 * A completed activity as the domain sees it. [elapsedTimeSec] includes stopped time and is the anchor's time
 * base, because recovery intervals only carry elapsed time; [movingTimeSec] excludes stops and is what volume uses.
 */
data class RunActivity(
    val id: String,
    val startDateLocal: LocalDateTime,
    val type: String?,
    val distanceM: Double?,
    val movingTimeSec: Int?,
    val elapsedTimeSec: Int?,
    val race: Boolean,
    val pairedEventId: Long?,
    val intervals: List<ActivityInterval> = emptyList(),
)

/** One interval intervals.icu detected inside an activity; [type] is e.g. `WORK` or `RECOVERY`; [elapsedTimeSec] includes stops. */
data class ActivityInterval(
    val type: String,
    val elapsedTimeSec: Int,
    val distanceM: Double,
)

/** A race result the user entered by hand. */
data class ManualRaceResult(
    val date: LocalDate,
    val distanceM: Double,
    val timeSec: Double,
)

/** One day of wellness data; [values] holds only the numeric fields present that day. */
data class WellnessRecord(
    val date: LocalDate,
    val values: Map<String, Double>,
)
