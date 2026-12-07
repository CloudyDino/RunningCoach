package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatMinutes
import com.runningcoach.domain.formatVolume
import kotlinx.datetime.toKotlinLocalDate

/**
 * The Limited card (SPEC AC 80–83, 233): on a limited day, resolved from the athlete's away periods and LIMITED calendar
 * spans only (never a limited weekday of the run pattern), a long run or session from today becomes one easy step at the
 * least of its own volume, the day's cap and the largest other easy run of its week, and an easy run over the cap is
 * shortened to it. Each is an ordinary workout edit (AC 82). The race is exempt (AC 208).
 */
internal object LimitedRule {
    private const val CITATION =
        "App default (no book source): a limited day holds easy running only, within its time cap at the slow edge of the E band"

    fun drafts(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val spans = input.calendarSpans.filter { it.restricts }
        if (spans.isEmpty()) return emptyList()
        return plan.workouts
            .filter { it.date >= input.today && it.kind != WorkoutKind.RACE && it.workout.doc != null }
            .mapNotNull { workout ->
                val day = Availabilities.resolve(spans, workout.date.toKotlinLocalDate())
                if (day.availability != Availability.LIMITED) return@mapNotNull null
                // A cap converts to volume at the slow edge of the plan's E band (AC 51); without one it caps nothing.
                val cap =
                    day.capSec?.let { sec ->
                        plan.paces[Zone.E]?.let { e ->
                            val unit = plan.method.volumeUnit
                            ProgressionRule.capVolume(sec, unit, e.slowSecPerMi, plan.distanceUnit) *
                                ProgressionRule.roundingUnit(unit, plan.distanceUnit)
                        }
                    }
                val limit = day.capSec?.let { " (at most ${formatMinutes(it.toDouble())})" }.orEmpty()
                if (workout.kind == WorkoutKind.EASY) shortenedToCap(plan, workout, cap, limit) else eased(plan, workout, cap, limit)
            }
    }

    /** [workout], a long run or session, as one easy step at the least of its volume, [cap] and its week's largest other easy run. */
    private fun eased(
        plan: AnalysedPlan,
        workout: ClassifiedWorkout,
        cap: Double?,
        limit: String,
    ): RuleDraft {
        val largestEasy = plan.week(workout.weekIndex).filter { it !== workout && it.kind == WorkoutKind.EASY }.maxOfOrNull { it.volume }
        val volume = listOfNotNull(workout.volume, cap, largestEasy).min()
        val kind = if (workout.kind == WorkoutKind.LONG) "long run" else "session"
        return draft(
            workout,
            listOf(easyLeaf(plan, volume, ownEasyPace(plan, workout))),
            "A limited day$limit holds easy running only: this $kind becomes an easy run of ${formatVolume(
                plan.method,
                volume,
                plan.distanceUnit,
            )}.",
            cap,
        )
    }

    /** [workout], an easy run, shortened to [cap]; null without a cap or when it is within it. */
    private fun shortenedToCap(
        plan: AnalysedPlan,
        workout: ClassifiedWorkout,
        cap: Double?,
        limit: String,
    ): RuleDraft? {
        if (cap == null || workout.volume <= cap + VOLUME_EPSILON) return null
        val steps = shortened(plan, workout, checkNotNull(workout.workout.doc).steps, workout.volume - cap) ?: return null
        return draft(
            workout,
            steps,
            "A limited day$limit: this easy run is shortened to ${formatVolume(plan.method, cap, plan.distanceUnit)}.",
            cap,
            ProposedChange.SHORTEN,
        )
    }

    private fun draft(
        workout: ClassifiedWorkout,
        steps: List<StepNode>,
        reason: String,
        cap: Double?,
        change: ProposedChange? = null,
    ): RuleDraft =
        RuleDraft(
            ruleId = RuleIds.LIMITED,
            reason = reason,
            citation = CITATION,
            target = workout,
            afterSteps = steps,
            currentValue = null,
            proposedValue = null,
            groupKey = null,
            comparedValues = listOf(cap?.toString().orEmpty()),
            change = change,
        )
}
