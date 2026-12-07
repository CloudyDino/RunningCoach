package com.runningcoach.domain

import java.time.LocalDate
import java.time.LocalDateTime

/** International mile in metres; every sec/mi pace and `mi` amount converts through this. */
const val METERS_PER_MILE = 1609.344

const val SECONDS_PER_MINUTE = 60

const val SECONDS_PER_HOUR = 3600

// Standard race distances in metres: the anchor normalisation targets and the race distances plans name.
const val FIVE_K_M = 5000.0
const val TEN_K_M = 10000.0
const val FIFTEEN_K_M = 15000.0
const val HALF_MARATHON_M = 21097.5
const val MARATHON_M = 42195.0

/**
 * Weeks of history behind the anchor and the default volume ceiling. The one definition: the app layer
 * (Step 1.7 AthleteSession) and analytics (Step 1.5) reference this rather than declaring their own.
 */
const val LOOKBACK_WEEKS = 26

/** Activity types that count as running, for anchors here and for volume in analytics (SPEC "Running activity types"). */
val RUN_TYPES = setOf("Run", "TrailRun", "VirtualRun")

/** A pace target in seconds per mile; [fastSecPerMi] is the smaller number. */
data class PaceBand(
    val fastSecPerMi: Double,
    val slowSecPerMi: Double,
)

/** The band's middle, the pace a step's missing distance or time is estimated at. */
val PaceBand.midSecPerMi: Double get() = (fastSecPerMi + slowSecPerMi) / 2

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

/**
 * Unit a distance step is written in; as a plan's unit, the one its titles, distance steps and paces are written in
 * (QA-6): a plan is written in the athlete's display unit at the time, and a plan stored without one is in miles.
 */
enum class DistanceUnit(
    /** Metres in one of this unit. */
    val metres: Double,
    /** The unit as workout text and titles write it: `mi` or `km`. */
    val label: String,
) {
    MI(METERS_PER_MILE, "mi"),
    KM(METERS_PER_KM, "km"),
}

/** Metres in a kilometre. */
const val METERS_PER_KM = 1000.0

/** One node of a workout: a single step or a repeat block. */
sealed interface StepNode

/**
 * A single workout step; a distance step carries [distanceUnit], a time step only [durationSec]. [unreadPaceUnits] is
 * the unit of a pace target intervals.icu returned that could not be read (null: none, or read into [pace]), so
 * verification names it instead of a target silently gone (batch B COR-2).
 */
data class LeafStep(
    val label: String?,
    val durationSec: Int?,
    val distanceM: Double?,
    val distanceUnit: DistanceUnit?,
    val pace: PaceBand?,
    val intensity: StepIntensity,
    val unreadPaceUnits: String? = null,
    /**
     * The one pace in sec/mi a calendar workout's step states when its target is a single value, not a range: [pace] is
     * then a band either side of it, and the pace check judges and quotes this (DOMAIN "Calendar workouts").
     */
    val statedPace: Double? = null,
) : StepNode

/** What a step is measured in: a distance, in the unit it was written in when it names one, or a time. */
sealed interface StepAmount {
    data class Distance(
        val meters: Double,
        val unit: DistanceUnit?,
    ) : StepAmount

    data class Time(
        val seconds: Int,
    ) : StepAmount
}

/**
 * The amount this step is written in: its distance when it is a distance step (it names a unit, or has no time), else
 * its time; null with neither. intervals.icu reads a paced time step back with a derived distance and no unit, so that
 * step stays a time step and never shows as a distance.
 */
val LeafStep.statedAmount: StepAmount?
    get() {
        val distance = distanceM
        val duration = durationSec
        return when {
            distance != null && (distanceUnit != null || duration == null) -> StepAmount.Distance(distance, distanceUnit)
            duration != null -> StepAmount.Time(duration)
            else -> null
        }
    }

/**
 * Step labels the generator writes and the title deriver, classifier and rules read back. Compare with
 * [hasLabel], never by letter case.
 */
object StepLabels {
    const val EASY = "easy"
    const val LONG = "long"
    const val RACE = "race"
    const val WARM_UP = "warm up"
    const val COOL_DOWN = "cool down"
    const val STRIDES = "strides"
    const val JOG = "jog"
    const val WALK = "walk"
    const val WALK_BACK = "walk back"
    const val T = "T"
    const val I = "I"
    const val R = "R"
    const val SUB_T = "sub-T"

    // Spellings read back from hand-written workouts; the generator writes none of these.
    const val STRIDE = "stride"
    const val HILL_SPRINT = "hill sprint"
    const val HILL_SPRINTS = "hill sprints"
}

/** Whether this step's label is [label], ignoring surrounding whitespace and letter case. */
fun LeafStep.hasLabel(label: String): Boolean = this.label?.trim().equals(label, ignoreCase = true)

/** [steps] performed [reps] times in order. */
data class RepeatBlock(
    val reps: Int,
    val steps: List<LeafStep>,
) : StepNode

/**
 * The block's work step: its first INTERVAL step, else its first step that is not a recovery, else its first step;
 * null for an empty block. Titles and step lists name a repeat by it.
 */
val RepeatBlock.work: LeafStep?
    get() =
        steps.firstOrNull { it.intensity == StepIntensity.INTERVAL }
            ?: steps.firstOrNull { it.intensity != StepIntensity.REST }
            ?: steps.firstOrNull()

/** A structured workout. */
data class WorkoutDoc(
    val steps: List<StepNode>,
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
    val name: String? = null,
    val averageHeartrate: Double? = null,
)

/** The run's average moving pace in seconds per mile, or null without a positive distance and a moving time. */
val RunActivity.paceSecPerMi: Double?
    get() {
        val distance = distanceM?.takeIf { it > 0 } ?: return null
        val time = movingTimeSec ?: return null
        return time / (distance / METERS_PER_MILE)
    }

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
