package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.volume
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * One rule's proposal before the engine turns it into a suggestion. [target] and [afterSteps] describe a workout
 * edit; an advisory has neither and states [currentValue]/[proposedValue]. Drafts of one rule sharing a [groupKey]
 * come from one action; [comparedValues] are the inputs the rule compared, part of the fingerprint. An untargeted draft
 * states its [action], if any (a targeted one is a `WorkoutEdit`); [threshold] is the threshold card's basis. [change]
 * names the edit made when it is not the rule's usual one ([Rule.change]).
 */
internal data class RuleDraft(
    val ruleId: String,
    val reason: String,
    val citation: String,
    val target: ClassifiedWorkout?,
    val afterSteps: List<StepNode>?,
    val currentValue: String?,
    val proposedValue: String?,
    val groupKey: String?,
    val comparedValues: List<String>,
    val action: SuggestionAction? = null,
    val threshold: ThresholdBasis? = null,
    val change: ProposedChange? = null,
)

// Below this share of their size left, easy steps are cut away entirely.
private const val EMPTY_FACTOR = 1e-9

/**
 * One easy step of [volume] in [plan]'s method unit (metres for distance, seconds for time) at [pace], by default the
 * plan's easy pace.
 */
internal fun easyLeaf(
    plan: AnalysedPlan,
    volume: Double,
    pace: PaceBand? = plan.paces[Zone.E],
): LeafStep =
    when (plan.method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> LeafStep(StepLabels.EASY, null, volume, DistanceUnit.MI, pace, StepIntensity.ACTIVE)
        VolumeUnit.TIME_SEC -> LeafStep(StepLabels.EASY, volume.roundToInt(), null, null, pace, StepIntensity.ACTIVE)
    }

/**
 * One easy step lasting as long as [workout] is planned to, at the plan's easy pace; a timed step without a pace,
 * which cannot be written, when the plan has no labelled easy pace to convert a distance at.
 */
internal fun easyOfEqualDuration(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
): LeafStep {
    val seconds = workout.zoneTimeSec.values.sum()
    val easy = plan.paces[Zone.E] ?: return LeafStep(StepLabels.EASY, seconds.roundToInt(), null, null, null, StepIntensity.ACTIVE)
    val volume =
        when (plan.method.volumeUnit) {
            VolumeUnit.DISTANCE_M -> seconds / easy.midSecPerMi * METERS_PER_MILE
            VolumeUnit.TIME_SEC -> seconds
        }
    return easyLeaf(plan, volume)
}

/**
 * [steps] with their top-level easy-zone steps scaled down together so the workout loses at least [reduction] in the
 * plan's unit, what they keep rounded down to a whole amount ([ProgressionRule.roundingUnit]); null when it
 * has no easy step to take it from or the cut would leave it empty. Repeats, strides and hills keep their size.
 */
internal fun shortened(
    plan: AnalysedPlan,
    steps: List<StepNode>,
    reduction: Double,
): List<StepNode>? {
    val easyLeaves = easyLeaves(plan, steps)
    val easyVolume = easyVolume(plan, steps)
    if (easyVolume <= 0.0) return null
    // What the easy steps keep, rounded down to a whole amount when that leaves any (the method's tenth of a mile or
    // minute, a tenth of a kilometre for steps stated in km), so a single easy step reads as the title states it and
    // the cut is never less than [reduction].
    val unit =
        if (plan.method.volumeUnit == VolumeUnit.DISTANCE_M && easyLeaves.all { it.distanceUnit == DistanceUnit.KM }) {
            METERS_PER_KM / TENTHS
        } else {
            ProgressionRule.roundingUnit(plan.method.volumeUnit)
        }
    val kept = (easyVolume - reduction).let { exact -> (floor(exact / unit + WHOLE_AMOUNT_SLACK) * unit).takeIf { it > 0.0 } ?: exact }
    val factor = (kept / easyVolume).coerceAtLeast(0.0)
    // A cut that takes all the easy running drops those steps rather than writing zero-length ones; with nothing
    // else in the workout there is nothing left to propose.
    if (factor < EMPTY_FACTOR) {
        return if (easyLeaves.size < steps.size) steps.filterNot { node -> easyLeaves.any { it === node } } else null
    }
    return steps.map { node ->
        if (node is LeafStep && easyLeaves.any { it === node }) {
            node.copy(distanceM = node.distanceM?.times(factor), durationSec = node.durationSec?.let { (it * factor).roundToInt() })
        } else {
            node
        }
    }
}

/** The volume of [steps]' top-level easy-zone steps in [plan]'s unit: all that [shortened] can take a cut from. */
internal fun easyVolume(
    plan: AnalysedPlan,
    steps: List<StepNode>,
): Double = easyLeaves(plan, steps).sumOf { it.copy(pace = it.pace ?: plan.paces[Zone.E]).volume(plan.method.volumeUnit) }

private fun easyLeaves(
    plan: AnalysedPlan,
    steps: List<StepNode>,
): List<LeafStep> = steps.filterIsInstance<LeafStep>().filter { WorkoutClassifier.leafZone(it) == Zone.E }

// Slack so an amount a float error short of a whole amount keeps it rather than dropping a whole unit.
private const val WHOLE_AMOUNT_SLACK = 1e-6

private const val METERS_PER_KM = 1000.0
private const val TENTHS = 10

/** The volume, in [plan]'s unit, of [workout] with [steps]: how the analysis will measure it once edited. */
internal fun workoutVolume(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
    steps: List<StepNode>,
): Double =
    WorkoutClassifier
        .classify(plan.folder, listOf(workout.workout.copy(doc = WorkoutDoc(steps))), plan.method, null, plan.paces)
        .workouts
        .single()
        .volume

/**
 * The volume, in [plan]'s unit, of [workout]'s running outside repeat blocks with [steps]: the figure its derived title
 * leads with ("Easy 3.8 mi + 6 Strides"), and so the one a suggestion's title and reason name a cut run by.
 */
internal fun runningVolume(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
    steps: List<StepNode>,
): Double = workoutVolume(plan, workout, steps.filterIsInstance<LeafStep>())
