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
        val readBack = target?.workout?.doc?.steps
        // Accept writes the after text, so every proposed step must have an amount and a pace (AC 62, 63). The read-back
        // steps carry no unit, so the workout's own description is edited line by line, each line keeping its unit; a
        // workout with steps but no description has no text to keep, so its proposed steps are encoded whole.
        val description = target?.workout?.description
        val edited =
            if (target != null &&
                readBack != null &&
                afterSteps != null &&
                WorkoutClassifier.isComplete(WorkoutDoc(afterSteps))
            ) {
                if (description.isNullOrBlank()) {
                    // Without the source text a step's unit is known only when it carries one amount; a read-back step
                    // with both a distance and a duration could be re-encoded in the wrong unit, so that edit stays advisory.
                    afterSteps
                        .takeIf {
                            WorkoutClassifier.isFullyEncodable(WorkoutDoc(it)) && hasOneAmountEach(readBack) && hasOneAmountEach(it)
                        }?.let(WorkoutEncoder::encode)
                } else {
                    WorkoutTextEditor.edit(description, readBack, afterSteps)
                }
            } else {
                null
            }
        val after =
            if (target != null && afterSteps != null) {
                val method = checkNotNull(input.plan) { "A targeted draft comes from the analysed plan" }.method
                // A description that cannot be edited still gets a preview of the proposed steps; it is never written.
                val text = edited ?: stepsText(afterSteps)
                WorkoutSnapshot(TitleDeriver.derive(WorkoutDoc(afterSteps), null, method.titleStyle), afterSteps, text)
            } else {
                null
            }
        // An edit is only as sound as the zones it was built from, which only a fully labelled plan states.
        val writable = edited != null && input.methodKnown && input.fullyLabelled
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

    /**
     * [workout] as read, the `before` of a suggestion on it: its own description, which an edit rewrites, or its encoded
     * steps when it has steps but no description.
     */
    fun snapshot(workout: PlanWorkout): WorkoutSnapshot {
        val steps = workout.doc?.steps
        val description = workout.description
        val text =
            when {
                !description.isNullOrBlank() -> description
                steps != null && WorkoutClassifier.isFullyEncodable(workout.doc) -> WorkoutEncoder.encode(steps)
                else -> description.orEmpty()
            }
        return WorkoutSnapshot(workout.name, steps, text)
    }

    /** Whether every leaf of [steps] has exactly one of a duration and a distance, so its written unit is known. */
    private fun hasOneAmountEach(steps: List<StepNode>): Boolean =
        WorkoutDoc(steps).leaves().all { (it.durationSec == null) != (it.distanceM == null) }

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
