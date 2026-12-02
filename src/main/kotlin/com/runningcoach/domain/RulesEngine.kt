package com.runningcoach.domain

import com.runningcoach.domain.rules.InjuryRules
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.QualityRules
import com.runningcoach.domain.rules.RuleDraft
import com.runningcoach.domain.rules.VolumeRules

/**
 * The `R/AGENTS.md` §6 rules engine: reads a plan, activities and wellness and proposes edits, never writing. The
 * same input always gives the same suggestions in the same order (AC 28).
 */
object RulesEngine {
    // Display order across rules (AC 29); within one rule, target date then workout id.
    private val RULE_ORDER = listOf(RuleIds.INJURY_CONFIRM, RuleIds.rule(8)) + (0..7).map(RuleIds::rule) + RuleIds.THRESHOLD

    // Stands in for a step the encoder cannot write, so a preview never fails on a hand-written workout.
    private const val INCOMPLETE_STEP = "(step without amount or pace)"

    /** The suggestions for [input], ordered for display, with past-dated and rejected ones dropped. */
    fun analyse(input: AnalysisInput): List<Suggestion> =
        drafts(input)
            .filter { draft -> draft.target.let { it == null || it.date >= input.today } }
            .map { suggestion(it, input) }
            .filter { it.fingerprint !in input.rejectedFingerprints }
            .sortedWith(
                compareBy<Suggestion> { RULE_ORDER.indexOf(it.ruleId) }
                    .thenBy(nullsLast()) { it.targetDate }
                    .thenBy(nullsLast()) { it.targetWorkoutId },
            )

    private fun drafts(input: AnalysisInput): List<RuleDraft> {
        // An active report overrides every other rule (AC 31); the latest one sets the window.
        val report = input.injuryReports.filter { it.active }.maxByOrNull { it.startDate }
        if (report != null) return InjuryRules.rule8(input, report)
        return listOf(
            InjuryRules::confirm,
            LayoffRule::rule0,
            VolumeRules::rule1,
            VolumeRules::rule2,
            QualityRules::rule3,
            QualityRules::rule4,
            VolumeRules::rule5,
            QualityRules::rule6,
            InjuryRules::rule7,
            QualityRules::threshold,
        ).flatMap {
            it(input)
        }
    }

    private fun suggestion(
        draft: RuleDraft,
        input: AnalysisInput,
    ): Suggestion {
        val target = draft.target
        val afterSteps = draft.afterSteps
        val before = target?.let { snapshot(it.workout) }
        val after =
            if (target != null && afterSteps != null) {
                val method = checkNotNull(input.plan) { "A targeted draft comes from the analysed plan" }.method
                WorkoutSnapshot(TitleDeriver.derive(WorkoutDoc(afterSteps), null, method.titleStyle), afterSteps, stepsText(afterSteps))
            } else {
                null
            }
        // Accept writes the after text, so both the workout read and the proposed edit must encode (AC 62, 63), and an
        // edit is only as sound as the zones it was built from, which only a fully labelled plan states.
        val writable =
            target != null &&
                afterSteps != null &&
                target.fullyEncodable &&
                WorkoutClassifier.isFullyEncodable(WorkoutDoc(afterSteps)) &&
                input.methodKnown &&
                input.fullyLabelled
        return Suggestion(
            ruleId = draft.ruleId,
            reason = draft.reason,
            citation = draft.citation,
            targetWorkoutId = target?.workout?.id,
            targetDate = target?.date,
            groupId = draft.groupKey?.let { "${draft.ruleId}|$it" },
            writable = writable,
            before = before,
            after = after,
            currentValue = draft.currentValue,
            proposedValue = draft.proposedValue,
            fingerprint = fingerprint(draft.ruleId, target?.workout?.id, after?.text.orEmpty(), draft.comparedValues),
        )
    }

    /** [workout] as read, the `before` of a suggestion on it: its encoded steps when they encode, else its raw description. */
    fun snapshot(workout: PlanWorkout): WorkoutSnapshot {
        val steps = workout.doc?.steps
        val encodable = WorkoutClassifier.isFullyEncodable(workout.doc)
        val text = if (encodable && steps != null) WorkoutEncoder.encode(steps) else workout.description.orEmpty()
        return WorkoutSnapshot(workout.name, steps, text)
    }

    /** [steps] as workout text, laid out as [WorkoutEncoder.encode] does, marking each step it cannot write. */
    private fun stepsText(steps: List<StepNode>): String =
        steps.joinToString("\n\n") { node ->
            when (node) {
                is LeafStep -> leafText(node)
                is RepeatBlock -> (listOf("${node.reps}x") + node.steps.map(::leafText)).joinToString("\n")
            }
        }

    private fun leafText(leaf: LeafStep): String =
        if (WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(leaf)))) {
            WorkoutEncoder.encodeLeaf(leaf)
        } else {
            "- ${leaf.label.orEmpty()} $INCOMPLETE_STEP"
        }
}
