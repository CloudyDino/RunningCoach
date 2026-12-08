package com.runningcoach.domain

import kotlin.math.roundToLong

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

/**
 * [metres] as every title and step line shows a metric distance: whole metres below 1 km (`400 m`), else kilometres
 * to at most two decimals (`1 km`, `1.2 km`), never `1000 m`.
 */
fun metricDistanceText(metres: Double): String {
    val whole = metres.roundToLong()
    return if (whole < METERS_PER_KM) "$whole m" else "${formatDecimal(metres / METERS_PER_KM)} km"
}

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
