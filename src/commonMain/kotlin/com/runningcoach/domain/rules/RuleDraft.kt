package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DecimalRounding
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.StepAmount
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.VolumeMath
import com.runningcoach.domain.VolumeMath.UNIT_SLACK
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutTextEditor
import com.runningcoach.domain.Zone
import com.runningcoach.domain.ceilingOneDecimal
import com.runningcoach.domain.isWalk
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.roundIntegralDecimal
import com.runningcoach.domain.statedAmount
import com.runningcoach.domain.volume
import kotlinx.datetime.LocalDate
import kotlin.math.roundToInt

/**
 * One rule's proposal before the engine turns it into a suggestion. [target] and [afterSteps] describe a workout
 * edit; an advisory has neither and states [currentValue]/[proposedValue]. Drafts of one rule sharing a [groupKey]
 * come from one action; [comparedValues] are the inputs the rule compared, part of the fingerprint. An untargeted draft
 * states its [action], if any (a targeted one is a `WorkoutEdit`); [threshold] is the threshold card's basis. [change]
 * names the edit made when it is not the rule's usual one ([Rule.change]). [planDiff] and [notes] are a plan revision's
 * rows and lines, and [encodable] is false when a workout the revision changes cannot be written, which leaves it advisory.
 * [date] is the day an untargeted draft is about, which places it in its week (`RulesEngine.planFindings`); null for one
 * about the whole plan. [subject] is the workout an advisory that cannot edit it is about, which an accepted move
 * deviation for that workout answers for as it does for a [target] (move SPEC AC 120, 122); it is never written.
 * [problem] names the limit it breaks where its rule's [Rule.violation] cannot say which: rule 1's. [title] is the card's
 * own title, as rule 1's week card names its week; [edits] are the workouts such a card changes, with no [target].
 * [finding] is what a plan check quotes of it when its reason also describes its changes: the problem alone. [uncovered]
 * are the workouts among [edits] whose own cards still show, as the card does not fix their problem.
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
    val planDiff: List<PlanDiffLine> = emptyList(),
    val notes: List<String> = emptyList(),
    val encodable: Boolean = true,
    val date: LocalDate? = null,
    val subject: ClassifiedWorkout? = null,
    val problem: String? = null,
    val title: String? = null,
    val edits: List<WeekCut> = emptyList(),
    val finding: String? = null,
    val uncovered: Set<Long> = emptySet(),
) {
    /** The workout the draft is about: its [target], else its [subject]. */
    val about: ClassifiedWorkout? get() = target ?: subject
}

// Below this share of their size left, easy steps are cut away entirely: a ratio, not a volume.
private const val NEGLIGIBLE_SHARE_LEFT = 1e-9

private const val PERCENT = 100

/** [share] as a whole percent, rounded half-up, as a reason names a return share ("50%"). */
internal fun wholePercent(share: Double): Int = (share * PERCENT).roundToInt()

/**
 * [share] as a whole percent, except when rounding would make a violation equal [limit]; then show one decimal rounded
 * up so the breach remains visible (e.g. 35.4% over a 35% limit).
 */
internal fun percentageAboveLimit(
    share: Double,
    limit: Double,
): String {
    val percent = share * PERCENT
    val limitPercent = limit * PERCENT
    if (percent.roundToInt() != limitPercent.roundToInt()) return percent.roundToInt().toString()
    return ceilingOneDecimal(percent)
}

/**
 * One easy step of [volume] in [plan]'s method unit (metres for distance, written in the plan's unit, seconds for time)
 * at [pace], by default the plan's easy pace.
 */
internal fun easyLeaf(
    plan: AnalysedPlan,
    volume: Double,
    pace: PaceBand? = plan.paces[Zone.E],
): LeafStep =
    when (plan.method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> LeafStep(StepLabels.EASY, null, volume, plan.distanceUnit, pace, StepIntensity.ACTIVE)
        VolumeUnit.TIME_SEC -> LeafStep(StepLabels.EASY, volume.roundToInt(), null, null, pace, StepIntensity.ACTIVE)
    }

/** The easy pace a run edited to easy running keeps: [workout]'s own E-labelled pace, else [plan]'s ("pace bands stay"). */
internal fun ownEasyPace(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
): PaceBand? = WorkoutClassifier.labelledPaces(listOf(workout.workout))[Zone.E] ?: plan.paces[Zone.E]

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
 * [steps] of [workout] with their top-level easy-running steps scaled down together so the workout loses at least
 * [reduction] in the plan's unit; walk steps are never eligible, even when active or counted in the plan's volume.
 * Null when it has no easy-running step to take it from or the cut would leave it empty.
 * Repeats, strides and hills keep their size. What the easy steps keep is rounded down to a whole amount
 * ([ProgressionRule.roundingUnit]), and each scaled step is written as its description line states it (in that line's
 * unit) at the precision the encoder writes, its largest step taking off any rounding excess: so the volume the edit
 * writes, read back, is never above that whole amount, and the cut never less than [reduction].
 */
internal fun shortened(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
    steps: List<StepNode>,
    reduction: Double,
): List<StepNode>? {
    val easyLeaves = easyLeaves(plan, steps)
    val easyVolume = easyVolume(plan, steps)
    if (easyVolume <= 0.0) return null
    val written = writtenForms(workout)
    val amounts = easyLeaves.mapNotNull { leaf -> WrittenAmount.of(plan, written(leaf))?.let { leaf to it } }

    // What the easy steps keep, rounded down to a whole amount when that leaves any (a minute, or a tenth of the unit
    // the steps are written in, else of the plan's), so a single easy step reads as the title states it and the cut is
    // never less than [reduction].
    val writtenUnit =
        when {
            amounts.all { it.second.unit == DistanceUnit.KM } -> DistanceUnit.KM
            amounts.all { it.second.unit == DistanceUnit.MI } -> DistanceUnit.MI
            else -> plan.distanceUnit
        }
    val unit = ProgressionRule.roundingUnit(plan.method.volumeUnit, writtenUnit)
    val kept = (easyVolume - reduction).let { exact -> (VolumeMath.wholeUnits(exact, unit) * unit).takeIf { it > 0.0 } ?: exact }
    // A cut that takes all the easy running drops those steps rather than writing zero-length ones; with nothing
    // else in the workout there is nothing left to propose.
    if (kept / easyVolume < NEGLIGIBLE_SHARE_LEFT) {
        return if (easyLeaves.size < steps.size) steps.filterNot { node -> easyLeaves.any { it === node } } else null
    }
    // Each step as it will be written: scaled, then rounded as the encoder rounds it.
    val factor = kept / amounts.sumOf { it.second.volume }
    val own = amounts.map { (_, amount) -> amount.nearest(amount.own * factor) }.toMutableList()
    val over = amounts.indices.sumOf { amounts[it].second.volumeOf(own[it]) } - kept
    if (over > VOLUME_EPSILON) {
        // The largest step, the last of equals, gives up the rounding excess, rounded down to what can be written.
        val j = amounts.indices.reversed().maxBy { amounts[it].second.volumeOf(own[it]) }
        val amount = amounts[j].second
        own[j] = amount.roundedDown(own[j] - over / amount.perOwn)
    }
    val cut = amounts.mapIndexed { i, (leaf, amount) -> leaf to amount.takeIf { own[i] > 0.0 }?.withOwn(own[i]) }
    return steps
        .mapNotNull { node ->
            val replacement = cut.lastOrNull { (leaf, _) -> leaf === node }
            if (replacement != null) replacement.second else node
        }.ifEmpty { null }
}

/** [steps] of an easy run with [increase] more easy running, in the method's unit. */
internal fun extended(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
    steps: List<StepNode>,
    increase: Double,
): List<StepNode>? {
    if (workout.kind != WorkoutKind.EASY || increase <= VOLUME_EPSILON) return null
    val unit = ProgressionRule.roundingUnit(plan.method.volumeUnit, plan.distanceUnit)
    val units = VolumeMath.wholeUnits(increase - VOLUME_EPSILON, unit)
    if (units <= 0) return null
    return steps + easyLeaf(plan, units * unit, ownEasyPace(plan, workout))
}

/**
 * How [workout]'s description writes each of its top-level steps: the step in its line's unit with that amount alone
 * ([WorkoutTextEditor.asWritten]), else the step itself, which the encoder writes in its own stated amount.
 */
private fun writtenForms(workout: ClassifiedWorkout): (LeafStep) -> LeafStep {
    val steps =
        workout.workout.doc
            ?.steps
            .orEmpty()
    val lines =
        workout.workout.description
            ?.let { WorkoutTextEditor.asWritten(it, steps) }
            .orEmpty()
    val forms = steps.zip(lines).mapNotNull { (node, form) -> if (node is LeafStep && form != null) node to form else null }
    return { leaf -> forms.lastOrNull { it.first === leaf }?.second ?: leaf }
}

/**
 * A [leaf]'s written amount ([statedAmount]): [own] metres, in [unit], or seconds when [unit] is null, whose volume in
 * the plan's unit is [perOwn] per unit of [own]. [grid] is the step the encoder writes it in (a hundredth of a mile or
 * kilometre, a second), null for a distance with no unit, which is never written.
 */
internal class WrittenAmount private constructor(
    private val leaf: LeafStep,
    val own: Double,
    val unit: DistanceUnit?,
    val perOwn: Double,
    private val grid: Double?,
) {
    private val time = leaf.statedAmount is StepAmount.Time

    val volume: Double get() = volumeOf(own)

    fun volumeOf(amount: Double): Double = amount * perOwn

    /** [amount] as the encoder writes it: half-up to a hundredth of the unit, or a whole second. */
    fun nearest(amount: Double): Double = onGrid(amount, DecimalRounding.HALF_UP)

    /** [amount] rounded down to what the encoder can write. */
    fun roundedDown(amount: Double): Double = onGrid(amount + (grid ?: 0.0) * UNIT_SLACK, DecimalRounding.FLOOR)

    private fun onGrid(
        amount: Double,
        mode: DecimalRounding,
    ): Double {
        val step = grid ?: return amount
        return roundIntegralDecimal(amount / step, mode) * step
    }

    /** [leaf] with [amount] as its written amount, any other amount it carries scaled alike. */
    fun withOwn(amount: Double): LeafStep =
        if (time) {
            leaf.copy(durationSec = amount.roundToInt(), distanceM = leaf.distanceM?.times(amount / own))
        } else {
            leaf.copy(distanceM = amount, durationSec = leaf.durationSec?.let { (it * amount / own).roundToInt() })
        }

    companion object {
        /** [leaf]'s written amount in [plan]; null when it has none or no volume to scale. */
        fun of(
            plan: AnalysedPlan,
            leaf: LeafStep,
        ): WrittenAmount? {
            val volume = leaf.copy(pace = leaf.pace ?: plan.paces[Zone.E]).volume(plan.method.volumeUnit)
            if (volume <= 0.0) return null
            return when (val amount = leaf.statedAmount) {
                is StepAmount.Distance ->
                    WrittenAmount(leaf, amount.meters, amount.unit, volume / amount.meters, amount.unit?.let(::hundredth))
                is StepAmount.Time -> WrittenAmount(leaf, amount.seconds.toDouble(), null, volume / amount.seconds, 1.0)
                null -> null
            }
        }

        private fun hundredth(unit: DistanceUnit): Double = unit.metres / HUNDREDTHS
    }
}

/** The volume of [steps]' top-level easy-running steps in [plan]'s unit: all that [shortened] can take a cut from. */
internal fun easyVolume(
    plan: AnalysedPlan,
    steps: List<StepNode>,
): Double = easyLeaves(plan, steps).sumOf { it.copy(pace = it.pace ?: plan.paces[Zone.E]).volume(plan.method.volumeUnit) }

/**
 * [steps]' top-level easy-running steps, each step's zone read exactly as [plan] was classified
 * ([WorkoutClassifier.zoneIn]): on a calendar schedule its label decides, so a T, I, R or sub-T step stays work at any
 * pace and an easy, long, warm-up or cool-down step stays easy running at any pace, and its pace only for an unlabelled
 * step, so an unlabelled tempo is never taken for easy running.
 */
private fun easyLeaves(
    plan: AnalysedPlan,
    steps: List<StepNode>,
): List<LeafStep> = steps.filterIsInstance<LeafStep>().filter { !it.isWalk && WorkoutClassifier.zoneIn(plan, it) == Zone.E }

private const val HUNDREDTHS = 100

/** The volume, in [plan]'s unit, of [workout] with [steps]: how the analysis will measure it once edited. */
internal fun workoutVolume(
    plan: AnalysedPlan,
    workout: ClassifiedWorkout,
    steps: List<StepNode>,
): Double =
    WorkoutClassifier
        .classify(
            plan.folder,
            listOf(workout.workout.copy(doc = WorkoutDoc(steps))),
            plan.method,
            null,
            plan.paces,
            distanceUnit = plan.distanceUnit,
            walksCounted = plan.walksCounted,
        ).workouts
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
