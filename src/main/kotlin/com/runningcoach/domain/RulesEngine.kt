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
        val report = (input.injuryReports + calendarReports(input)).filter { it.active }.maxByOrNull { it.startDate }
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

    /**
     * Each SICK or INJURED span covering today as an active report (AC 32); one that has ended behaves as a resolved
     * report, which drives nothing (AC 33, 34). A span that an open in-app report starts within gives way to that report
     * (AC 35); a resolved one does not, so the span still covers today. Holidays never count (AC 38).
     */
    private fun calendarReports(input: AnalysisInput): List<InjuryReport> =
        input.calendarSpans
            .filter { span ->
                span.kind.illness &&
                    span.covers(input.today) &&
                    input.injuryReports.none { it.active && span.covers(it.startDate) }
            }.map { InjuryReport(it.first, it.name, resolvedOn = null, fromCalendar = true) }

    private fun suggestion(
        draft: RuleDraft,
        input: AnalysisInput,
    ): Suggestion {
        val target = draft.target
        val afterSteps = draft.afterSteps
        val before = target?.let { snapshot(it.workout) }
        val readBack = target?.workout?.doc?.steps
        // Accept writes the after text, so both the workout read and the proposed edit must encode (AC 62, 63). The
        // read-back steps carry no unit, so only the workout's own description is edited, line by line with each line
        // keeping its unit; a workout with steps but no description has no text to keep and its edit stays advisory
        // (AC 8). The incomplete-step marker of [stepsText] is thus only ever previewed, never written (AC 10).
        val description = target?.workout?.description
        val edited =
            if (target != null &&
                readBack != null &&
                afterSteps != null &&
                !description.isNullOrBlank() &&
                target.fullyEncodable &&
                WorkoutClassifier.isFullyEncodable(WorkoutDoc(afterSteps))
            ) {
                WorkoutTextEditor.edit(description, readBack, afterSteps)
            } else {
                null
            }
        val after =
            if (target != null && afterSteps != null) {
                val method = checkNotNull(input.plan) { "A targeted draft comes from the analysed plan" }.method
                // A description that cannot be edited still gets a preview of the proposed steps; it is never written.
                val text =
                    edited ?: stepsText(afterSteps, description?.let { WorkoutTextEditor.stepLines(it, readBack.orEmpty()) }.orEmpty())
                // The workout keeps its own name (an external builder's title included) unless the edit changes its title.
                val derived = TitleDeriver.derive(WorkoutDoc(afterSteps), null, method.titleStyle)
                val readBackTitle = readBack?.let { TitleDeriver.derive(WorkoutDoc(it), null, method.titleStyle) }
                val name = if (derived == readBackTitle) target.workout.name else derived
                WorkoutSnapshot(name, afterSteps, text)
            } else {
                null
            }
        val action = draft.action ?: target?.let { SuggestionAction.WorkoutEdit }
        // An edit is only as sound as the zones it was built from, which only a fully labelled plan states. A goal
        // update or a threshold write touches no workout, so it needs neither.
        val writable =
            when (action) {
                null, SuggestionAction.SetGoal -> false
                SuggestionAction.WorkoutEdit -> edited != null && input.methodKnown && input.fullyLabelled
                is SuggestionAction.StoreGoal, is SuggestionAction.WriteThreshold -> true
            }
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
            action = action,
            threshold = draft.threshold,
            targetKind = target?.kind,
            afterVolume = afterSteps?.let { steps -> target?.let { afterVolume(it, steps, input) } },
        )
    }

    /** The volume of [target] with [steps], as its plan's reasons state volumes. */
    private fun afterVolume(
        target: ClassifiedWorkout,
        steps: List<StepNode>,
        input: AnalysisInput,
    ): String {
        val plan = checkNotNull(input.plan) { "A targeted draft comes from the analysed plan" }
        val after = target.workout.copy(doc = WorkoutDoc(steps))
        return formatVolume(
            plan.method,
            WorkoutClassifier
                .classify(plan.folder, listOf(after), plan.method, null, plan.paces)
                .workouts
                .single()
                .volume,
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

    /**
     * [steps] as workout text, laid out as [WorkoutEncoder.encode] does. A step it cannot write keeps its [original]
     * line (SPEC AC 119), else is marked as incomplete.
     */
    private fun stepsText(
        steps: List<StepNode>,
        original: Map<LeafStep, String>,
    ): String {
        fun leafText(leaf: LeafStep): String =
            when {
                WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(leaf))) -> WorkoutEncoder.encodeLeaf(leaf)
                else -> original[leaf] ?: "- ${leaf.label.orEmpty()} $INCOMPLETE_STEP"
            }
        return steps.joinToString("\n\n") { node ->
            when (node) {
                is LeafStep -> leafText(node)
                is RepeatBlock -> (listOf("${node.reps}x") + node.steps.map(::leafText)).joinToString("\n")
            }
        }
    }
}
