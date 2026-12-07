package com.runningcoach.domain

import com.runningcoach.domain.rules.AwayRule
import com.runningcoach.domain.rules.InjuryRules
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.LimitedRule
import com.runningcoach.domain.rules.QualityRules
import com.runningcoach.domain.rules.RealignRule
import com.runningcoach.domain.rules.RuleDraft
import com.runningcoach.domain.rules.VolumeRules
import com.runningcoach.domain.rules.runningVolume
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * A workout edit as `RulesEngine.editedWorkout` builds it: its [name], the [text] a card shows, the workout's own
 * description edited line by line ([preview], null without one), and the text Accept writes ([written]), null when the
 * edit cannot be written and so is advisory.
 */
internal class EditedWorkout(
    val name: String,
    val text: String,
    val preview: String?,
    val written: String?,
)

/**
 * The `R/AGENTS.md` §6 rules engine: reads a plan, activities and wellness and proposes edits, never writing. The
 * same input always gives the same suggestions in the same order (AC 28).
 */
object RulesEngine {
    /** The suggestions for [input], ordered for display, with past-dated and rejected ones dropped. */
    fun analyse(input: AnalysisInput): List<Suggestion> =
        drafts(input)
            .filter { draft -> draft.target.let { it == null || it.date >= input.today.toKotlinLocalDate() } }
            .map { suggestion(it, input) }
            .filter { it.fingerprint !in input.rejectedFingerprints }
            .sortedWith(
                // Display order across rules is the rule table's (AC 29); within one rule, target date then workout id.
                compareBy<Suggestion> { Rule.of(it.ruleId)?.ordinal ?: -1 }
                    .thenBy(nullsLast()) { it.targetDate }
                    .thenBy(nullsLast()) { it.targetWorkoutId },
            )

    /**
     * Each plan-shape rule ([Rule.checkName]) that holds for [plan]'s method and type ([Rule.checks]), with its first
     * finding on [plan] as the analysis will read it once written, as of [today] (SPEC AC 115). Only the plan is judged:
     * there is no history, so it is held to its own ceiling and the basis it was built from.
     */
    fun planChecks(
        plan: GeneratedPlan,
        today: LocalDate,
    ): List<RuleCheck> {
        val spec = plan.spec
        val analysed =
            WorkoutClassifier.classify(
                plan.previewFolder,
                plan.written(),
                spec.method,
                spec.raceDate?.toJavaLocalDate(),
                requestedStartDate = spec.startDate.toJavaLocalDate(),
                distanceUnit = spec.distanceUnit,
            )
        return planChecks(analysed, today, spec.runsPerWeek, spec.volumeCeiling, spec.raceDate?.toJavaLocalDate(), spec.basis, plan.intent)
    }

    /**
     * [planChecks] of the [plan] already read, as a realigned plan's shifted workouts are (SPEC AC 145): held to the
     * [ceiling], its race on [raceDate], the [basis] it was built from and its [intent], at [runsPerWeek].
     */
    fun planChecks(
        plan: AnalysedPlan,
        today: LocalDate,
        runsPerWeek: Int,
        ceiling: Double?,
        raceDate: LocalDate?,
        basis: ProgressionBasis,
        intent: PlanIntent,
    ): List<RuleCheck> {
        val byRule = analyse(planInput(plan, today, runsPerWeek, ceiling, raceDate, basis, basis, intent)).groupBy { it.ruleId }
        return Rule.entries
            .filter { it.checks(plan.method.id, intent.planType) }
            .map { RuleCheck(it, byRule[it.id]?.firstOrNull(), checkNotNull(it.checkName(intent))) }
    }

    /**
     * Every finding of the plan-check rules on [plan], judged as [planChecks] judges it, each with its week, so a moved
     * plan's findings can be compared with the current plan's per rule and week (move SPEC AC 56, 57). [planBasis] is
     * null for an external plan, which rule 1 judges by the athlete's [basis] as the analysis does.
     */
    fun planFindings(
        plan: AnalysedPlan,
        today: LocalDate,
        runsPerWeek: Int,
        ceiling: Double?,
        raceDate: LocalDate?,
        basis: ProgressionBasis,
        planBasis: ProgressionBasis?,
        intent: PlanIntent,
    ): List<PlanFinding> = planFindingTargets(plan, today, runsPerWeek, ceiling, raceDate, basis, planBasis, intent).keys.toList()

    /**
     * [planFindings], each with the workouts its suggestions are about ([RuleDraft.about]), workout id to date: those a
     * move's accepted deviation of that finding covers (move SPEC AC 110, 120, 122); and the problems they name
     * ([RuleDraft.problem]), which a move's warning shows. With [downWeeksExempt] false, as a user's move is judged, rule
     * 1 holds a down week and the week after it to their levels too (QA-4).
     */
    fun planFindingTargets(
        plan: AnalysedPlan,
        today: LocalDate,
        runsPerWeek: Int,
        ceiling: Double?,
        raceDate: LocalDate?,
        basis: ProgressionBasis,
        planBasis: ProgressionBasis?,
        intent: PlanIntent,
        downWeeksExempt: Boolean = true,
    ): Map<PlanFinding, FindingDetail> {
        val checked = Rule.entries.filter { it.checks(plan.method.id, intent.planType) }.toSet()
        val targets = linkedMapOf<PlanFinding, MutableMap<Long, LocalDate>>()
        val problems = mutableMapOf<PlanFinding, MutableSet<String>>()
        val reasons = mutableMapOf<PlanFinding, MutableSet<String>>()
        val input = planInput(plan, today, runsPerWeek, ceiling, raceDate, basis, planBasis, intent).copy(downWeeksExempt = downWeeksExempt)
        drafts(input)
            .filter { draft -> draft.target.let { it == null || it.date >= today.toKotlinLocalDate() } }
            .forEach { draft ->
                val rule = Rule.of(draft.ruleId)?.takeIf { it in checked } ?: return@forEach
                val finding = PlanFinding(rule, (draft.target?.date?.toJavaLocalDate() ?: draft.date)?.let(::mondayOnOrBefore))
                val workouts = targets.getOrPut(finding) { mutableMapOf() }
                draft.about?.let { workouts[it.workout.id] = it.date.toJavaLocalDate() }
                draft.problem?.let { problems.getOrPut(finding) { linkedSetOf() } += it }
                reasons.getOrPut(finding) { linkedSetOf() } += draft.reason
            }
        return targets.mapValues { (finding, workouts) ->
            FindingDetail(workouts, problems[finding].orEmpty(), reasons[finding].orEmpty().toList())
        }
    }

    /** The input [planChecks] and [planFindings] judge [plan] with: the plan alone, with no history. */
    private fun planInput(
        plan: AnalysedPlan,
        today: LocalDate,
        runsPerWeek: Int,
        ceiling: Double?,
        raceDate: LocalDate?,
        basis: ProgressionBasis,
        planBasis: ProgressionBasis?,
        intent: PlanIntent,
    ): AnalysisInput =
        AnalysisInput(
            today = today,
            plan = plan,
            methodKnown = true,
            runsPerWeek = runsPerWeek,
            volumeCeiling = ceiling,
            activities = emptyList(),
            activitiesFrom = today,
            wellness = emptyList(),
            injuryReports = emptyList(),
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = raceDate,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            athleteBasis = basis,
            planBasis = planBasis,
            planIntent = intent,
        )

    private fun drafts(input: AnalysisInput): List<RuleDraft> {
        // An active report overrides every other rule (AC 31); the latest one sets the window.
        val report = (input.injuryReports + calendarReports(input)).filter { it.active }.maxByOrNull { it.startDate }
        if (report != null) return InjuryRules.rule8(input, report)
        // A finding the athlete accepted as a move's deviation is not raised again while it applies (move SPEC AC 120-126).
        val live = input.plan?.let { PlanDeviations.live(input.acceptedDeviations, it) }.orEmpty()
        return listOf(
            InjuryRules::confirm,
            LayoffRule::rule0,
            AwayRule::drafts,
            LimitedRule::drafts,
            RealignRule::drafts,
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
        }.filterNot { draft ->
            val about = draft.about
            Rule.of(draft.ruleId)?.let {
                PlanDeviations.acknowledges(live, it, about?.workout?.id, about?.date?.toJavaLocalDate() ?: draft.date, input.planIntent)
            } == true
        }
    }

    /**
     * Each UNAVAILABLE SICK or INJURED span covering today as an active report (AC 32, AC 17); one that has ended behaves
     * as a resolved report, which drives nothing (AC 33, 34). A span that an open in-app report starts within gives way to
     * that report (AC 35); a resolved one does not, so the span still covers today. Holidays and away periods never
     * count (AC 38).
     */
    private fun calendarReports(input: AnalysisInput): List<InjuryReport> =
        input.calendarSpans
            .filter { span ->
                span.stopsTraining &&
                    span.covers(input.today.toKotlinLocalDate()) &&
                    input.injuryReports.none { it.active && span.covers(it.startDate) }
            }.map { InjuryReport(it.first, it.name, resolvedOn = null, fromCalendar = true) }

    /** A draft's edit of [target] to [afterSteps], in the analysed [plan]. */
    private class Targeted(
        val target: ClassifiedWorkout,
        val afterSteps: List<StepNode>,
        val plan: AnalysedPlan,
    )

    private fun suggestion(
        draft: RuleDraft,
        input: AnalysisInput,
    ): Suggestion {
        val target = draft.target
        val afterSteps = draft.afterSteps
        val before = target?.let { snapshot(it.workout) }
        val readBack = target?.workout?.doc?.steps
        val method = input.plan?.method
        val targeted =
            if (target != null && afterSteps != null) {
                Targeted(target, afterSteps, checkNotNull(input.plan) { "A targeted draft comes from the analysed plan" })
            } else {
                null
            }
        val edit = targeted?.let { editedWorkout(it.target, it.afterSteps, it.plan.method, it.plan.distanceUnit) }
        val previewText = edit?.preview
        val edited = edit?.written
        // What the fingerprint hashes: the written edit, else the proposed steps with each unwritable step marked, never
        // the preview, so how an advisory edit is shown can change without bringing back a rejected card (AC 65, 66).
        val stableText =
            if (afterSteps != null && edit != null) edited ?: stepsText(afterSteps, checkNotNull(targeted).plan.distanceUnit) else ""
        val after = edit?.let { WorkoutSnapshot(it.name, afterSteps, it.text) }
        val panes =
            if (before != null && after != null && targeted != null) {
                shownPanes(before, after, readBack, previewText, targeted.plan.distanceUnit)
            } else {
                null
            }
        val action = draft.action ?: target?.let { SuggestionAction.WorkoutEdit }
        // An edit is only as sound as the zones it was built from, which only a fully labelled plan states. A goal
        // update or a threshold write touches no workout, so it needs neither. A revision is only written for the applied
        // plan built here, for the athlete its record names, and only when every workout it changes can be written
        // (SPEC AC 61, 75).
        val writable =
            when (action) {
                null -> false
                SuggestionAction.WorkoutEdit -> edited != null && input.methodKnown && input.fullyLabelled
                is SuggestionAction.StoreGoal, is SuggestionAction.WriteThreshold -> true
                is SuggestionAction.ReviseForAway ->
                    input.methodKnown && input.fullyLabelled && input.revisable == Revisable.YES && draft.encodable
                // Only the applied plan built here gets the card, so its proposal alone decides (SPEC AC 145).
                is SuggestionAction.Realign -> action.proposal.acceptable
            }
        return Suggestion(
            ruleId = draft.ruleId,
            reason = draft.reason,
            citation = draft.citation,
            targetWorkoutId = target?.workout?.id,
            targetDate = target?.date?.toJavaLocalDate(),
            groupId = draft.groupKey?.let { "${draft.ruleId}|$it" },
            writable = writable,
            before = panes?.first ?: before,
            after = panes?.second ?: after,
            currentValue = draft.currentValue,
            proposedValue = draft.proposedValue,
            fingerprint = fingerprint(draft.ruleId, target?.workout?.id, stableText, draft.comparedValues),
            action = action,
            threshold = draft.threshold,
            targetKind = target?.kind,
            afterVolume = targeted?.let { runningVolume(it.plan, it.target, it.afterSteps) },
            volumeUnit = method?.volumeUnit?.takeIf { after != null },
            change = (draft.change ?: Rule.of(draft.ruleId)?.change).takeIf { after != null },
            planDiff = draft.planDiff,
            notes = draft.notes + PlanDeviations.droppedNotes(droppedDeviations(action, target, input).takeIf { writable }.orEmpty()),
            advisoryReason = input.revisable.reason.takeIf { action is SuggestionAction.ReviseForAway },
            walksCounted = targeted?.plan?.walksCounted ?: false,
            problem = draft.problem,
        )
    }

    /**
     * The live accepted deviations of the sessions accepting [action] changes, which their record then drops (move SPEC
     * AC 150, 152): a workout edit's [target]'s, or those of the workouts an Away card's revision changes from its first
     * day on, its revised workouts laid out as Accept lays them out.
     */
    private fun droppedDeviations(
        action: SuggestionAction?,
        target: ClassifiedWorkout?,
        input: AnalysisInput,
    ): List<AcceptedDeviation> {
        val plan = input.plan ?: return emptyList()
        return when (action) {
            SuggestionAction.WorkoutEdit ->
                PlanDeviations.involving(
                    PlanDeviations.live(input.acceptedDeviations, plan),
                    target?.workout?.id,
                )
            is SuggestionAction.ReviseForAway -> {
                val first = input.firstChangeableDay
                val revised =
                    PlanRevision.workouts(
                        plan.workouts.map { it.workout to it.date.toJavaLocalDate() },
                        action.ops,
                        first.minusDays(1),
                        mondayOnOrBefore(first),
                    )
                PlanDeviations.carry(input.acceptedDeviations, plan, revised).dropped.filter { it.date >= first.toKotlinLocalDate() }
            }
            else -> emptyList()
        }
    }

    /**
     * [before] and [after] with the text the diff shows ([WorkoutSnapshot.shown]) rendered alike, so the panes differ only
     * where the steps do (SPEC AC 118); the texts written and compared stay as they are. An edited description
     * ([previewText]) is shown with each step line as the encoder writes it in that line's unit; proposed steps that are
     * not an edit, against the read-back steps written the same way. Titles stay as they are: a new title is written.
     * Null when the read-back steps cannot be rendered so. Steps that are not an edit are written with paces per [unit].
     */
    private fun shownPanes(
        before: WorkoutSnapshot,
        after: WorkoutSnapshot,
        readBack: List<StepNode>?,
        previewText: String?,
        unit: DistanceUnit,
    ): Pair<WorkoutSnapshot, WorkoutSnapshot>? {
        val afterSteps = after.steps ?: return null
        val steps = readBack ?: return null
        val texts =
            if (previewText != null) {
                val shownBefore = WorkoutTextEditor.normalised(before.text, steps) ?: return null
                val edited = WorkoutTextEditor.edit(shownBefore, steps, afterSteps, unit) ?: return null
                shownBefore to (WorkoutTextEditor.normalised(edited, afterSteps) ?: return null)
            } else {
                stepsText(steps, unit, WorkoutEncoder::shownAmount) to stepsText(afterSteps, unit, WorkoutEncoder::shownAmount)
            }
        return before.copy(shown = "${before.name}\n${texts.first}") to after.copy(shown = "${after.name}\n${texts.second}")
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
     * [target] edited to [afterSteps] as Accept writes it. The read-back steps carry no unit, so the proposed workout is
     * the workout's own description edited line by line, each line keeping its unit, and unchanged lines and steps the
     * encoder cannot write copied as they are ([EditedWorkout.preview], SPEC AC 119); a workout with steps but no
     * description has no text to keep. Accept writes the edit, so both the workout read and the proposed steps must
     * encode ([EditedWorkout.written], AC 62, 63); any other edit is advisory (AC 8), and the incomplete-step marker of
     * [stepsText] is only ever previewed, never written (AC 10). The workout keeps its own name (an external builder's
     * title included) unless the edit changes its title. A title states a distance in the plan's [unit] (QA-6), and the
     * steps an edit inserts write their paces per it where no line beside them says otherwise.
     */
    internal fun editedWorkout(
        target: ClassifiedWorkout,
        afterSteps: List<StepNode>,
        method: TrainingMethod,
        unit: DistanceUnit,
    ): EditedWorkout {
        val readBack = target.workout.doc?.steps
        val description = target.workout.description
        val preview =
            if (readBack != null && !description.isNullOrBlank()) {
                WorkoutTextEditor.edit(description, readBack, afterSteps, unit)
            } else {
                null
            }
        val written = preview?.takeIf { target.fullyEncodable && WorkoutClassifier.isFullyEncodable(WorkoutDoc(afterSteps)) }
        val derived = TitleDeriver.derive(WorkoutDoc(afterSteps), null, method.titleStyle, unit)
        val readBackTitle = readBack?.let { TitleDeriver.derive(WorkoutDoc(it), null, method.titleStyle, unit) }
        val name = if (derived == readBackTitle) target.workout.name else derived
        // A description that cannot be edited still gets a preview of the proposed steps; it is never written.
        return EditedWorkout(name, preview ?: stepsText(afterSteps, unit), preview, written)
    }

    /**
     * [target]'s workout edited to [afterSteps] ([editedWorkout]): named and described as the edit is shown, with
     * [afterSteps] as its steps; and the text Accept writes for it, null when the edit can only be previewed.
     */
    internal fun editedPlanWorkout(
        target: ClassifiedWorkout,
        afterSteps: List<StepNode>,
        method: TrainingMethod,
        unit: DistanceUnit,
    ): Pair<PlanWorkout, String?> {
        val edit = editedWorkout(target, afterSteps, method, unit)
        return target.workout.copy(name = edit.name, description = edit.text, doc = WorkoutDoc(afterSteps)) to edit.written
    }

    /**
     * An edited [workout] as Accept writes it: with its [written] text; null without one, as the preview text is never
     * written (SPEC AC 62, 63), which leaves what changes it advisory only.
     */
    internal fun writtenWorkout(
        workout: PlanWorkout,
        written: String?,
    ): PlanWorkout? = written?.let { workout.copy(description = it) }

    /**
     * [steps] as workout text, laid out as [WorkoutEncoder.encode] does with each step's [amount] and paces per
     * [paceUnit], marking each step it cannot write.
     */
    private fun stepsText(
        steps: List<StepNode>,
        paceUnit: DistanceUnit,
        amount: (LeafStep) -> String = WorkoutEncoder::amount,
    ): String =
        steps.joinToString("\n\n") { node ->
            when (node) {
                is LeafStep -> leafText(node, amount, paceUnit)
                is RepeatBlock -> (listOf("${node.reps}x") + node.steps.map { leafText(it, amount, paceUnit) }).joinToString("\n")
            }
        }

    private fun leafText(
        leaf: LeafStep,
        amount: (LeafStep) -> String,
        paceUnit: DistanceUnit,
    ): String =
        if (WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(leaf)))) {
            WorkoutEncoder.encodeLeaf(leaf, amount(leaf), paceUnit)
        } else {
            "- ${leaf.label.orEmpty()} $INCOMPLETE_STEP"
        }
}
