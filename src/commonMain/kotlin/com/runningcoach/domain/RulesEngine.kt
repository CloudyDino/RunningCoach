package com.runningcoach.domain

import com.runningcoach.domain.rules.AwayRule
import com.runningcoach.domain.rules.CalendarRules
import com.runningcoach.domain.rules.InjuryRules
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.domain.rules.LimitedRule
import com.runningcoach.domain.rules.QualityRules
import com.runningcoach.domain.rules.RealignRule
import com.runningcoach.domain.rules.RuleDraft
import com.runningcoach.domain.rules.VolumeRules
import com.runningcoach.domain.rules.runningVolume
import com.runningcoach.domain.rules.shownVolume
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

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
    /** Display order across rules is the rule table's (AC 29); within one rule, target date then workout id. */
    val displayOrder: Comparator<Suggestion> =
        compareBy<Suggestion> { Rule.of(it.ruleId)?.ordinal ?: -1 }
            .thenBy(nullsLast()) { it.targetDate }
            .thenBy(nullsLast()) { it.targetWorkoutId }

    /**
     * The suggestions for [input], ordered for display, with past-dated and rejected ones dropped, and none that would edit
     * a workout a rule 1 week card still shown already changes ([withoutWeekCovered]); a finding (`planFindings`) and a
     * plan check (`planChecks`) still count each.
     */
    fun analyse(input: AnalysisInput): List<Suggestion> = analyse(input, consolidated = true)

    /** [analyse], with the rule 1 and 2 cards a week card covers kept when not [consolidated], as each rule's check reads them. */
    private fun analyse(
        input: AnalysisInput,
        consolidated: Boolean,
    ): List<Suggestion> =
        drafts(input)
            .filter { draft -> draft.target.let { it == null || it.date >= input.today } }
            .map { it to suggestion(it, input) }
            .filter { it.second.fingerprint !in input.rejectedFingerprints }
            .let { if (consolidated) withoutWeekCovered(it) else it }
            .map { it.second }
            .sortedWith(displayOrder)

    /**
     * The suggestions for the loose calendar workouts of [input]'s plan, a calendar schedule (`CalendarSchedule`, DOMAIN
     * "Calendar workouts"), whose other workouts, [AnalysisInput.fixedWorkoutIds], count as load and are never edited:
     * the plan rules that need no plan intent, method or race, and [CalendarRules]. Each is marked
     * [Suggestion.calendarWorkout] and its edit is a [SuggestionAction.CalendarEdit]. With [withPlan], a plan applied
     * beside them, only those about a loose workout, or a week card editing loose workouts, are kept: the plan's own
     * analysis says what concerns its weeks.
     * Ordered for display, past-dated and rejected ones dropped, as [analyse].
     */
    fun analyseCalendar(
        input: AnalysisInput,
        withPlan: Boolean,
    ): List<Suggestion> =
        calendarDrafts(input)
            .filter { draft ->
                val about = draft.about
                // A rule 1 week card is about the loose workouts it edits, never the plan's (WeekSpreads.spread skips them).
                (about == null || about.workout.id !in input.fixedWorkoutIds) && (!withPlan || about != null || draft.edits.isNotEmpty())
            }.filter { draft -> draft.target.let { it == null || it.date >= input.today } }
            .map { it to suggestion(it, input, calendar = true) }
            .filter { it.second.fingerprint !in input.rejectedFingerprints }
            .let(::withoutWeekCovered)
            .map { it.second }
            .sortedWith(displayOrder)

    /**
     * By Monday, the volume the plan of [input] is held to each week ending today or later by its own rule 1
     * (`VolumeRules.weekLimits`): loose calendar workouts beside the applied plan are held to these (DOMAIN "Calendar
     * workouts").
     */
    fun planWeekLimits(input: AnalysisInput): Map<LocalDate, Double> = VolumeRules.weekLimits(input)

    /**
     * The calendar workout checks' drafts: rule 8 alone while an injury report is open, as for a plan (AC 31); else rule 0,
     * time away, limited days, rule 1's weekly volume and per-run length, rule 2's long-run share, hard days and paces.
     */
    private fun calendarDrafts(input: AnalysisInput): List<RuleDraft> {
        val report = activeInjury(input)
        if (report != null) return InjuryRules.rule8(input, report)
        return listOf(
            LayoffRule::rule0,
            CalendarRules::unavailableDays,
            LimitedRule::drafts,
            VolumeRules::calendarRule1,
            VolumeRules::perRunCuts,
            VolumeRules::spikeRules,
            VolumeRules::calendarRule2,
            CalendarRules::hardDays,
            CalendarRules::paces,
        ).flatMap { it(input) }
    }

    /**
     * [built] suggestions, each with its draft, without the rule 1 and 2 ones about a workout a rule 1 week card among them
     * already changes ([RuleDraft.edits]): the card cuts a long run within its share and, on a calendar schedule, a run to
     * its per-run limit, so their own cards would edit the same workout again; a long run the card can't bring within its
     * share ([RuleDraft.uncovered]) keeps its rule 2 card. A rule 9 card that edits a workout a rule 1 week card changes
     * is dropped too, so no two cards change one run. Only a week card still shown covers them, so once the athlete
     * dismisses it, the cards it stood in for come back.
     */
    private fun withoutWeekCovered(built: List<Pair<RuleDraft, Suggestion>>): List<Pair<RuleDraft, Suggestion>> {
        val weekCardEdited =
            built
                .filter { (d, _) -> d.ruleId == RuleIds.rule(1) }
                .flatMap { (d, _) -> d.edits.map { it.run.workout.id } }
                .toSet()
        // A rule 9 card that would re-edit a run a rule 1 week card changes; it comes back if still due after that.
        val reEdits = { d: RuleDraft -> d.ruleId == RuleIds.rule(9) && d.edits.any { it.run.workout.id in weekCardEdited } }
        val kept = built.filterNot { (d, _) -> reEdits(d) }
        val edited = kept.flatMap { (d, _) -> d.edits.map { it.run.workout.id } }.toSet()
        val spikeRuns =
            kept
                .filter { (draft, _) -> draft.ruleId == RuleIds.rule(9) }
                .flatMap { (draft, _) -> listOfNotNull(draft.about?.workout?.id) + draft.edits.map { it.run.workout.id } }
                .toSet()
        if (edited.isEmpty() && spikeRuns.isEmpty()) return kept
        // A long run the card can't bring within its share keeps only its rule 2 card (review RR2-2).
        val shareFixed = weekCardEdited - kept.flatMap { (d, _) -> d.uncovered }.toSet()
        return kept.filterNot { (d, _) ->
            val about = d.about?.workout?.id
            val perRunAdvisoryId = d.comparedValues.firstOrNull()?.toLongOrNull()
            d.edits.isEmpty() &&
                (
                    (d.ruleId == RuleIds.rule(1) && (about in edited || about in spikeRuns || perRunAdvisoryId in spikeRuns)) ||
                        (d.ruleId == RuleIds.rule(9) && about in edited) ||
                        (d.ruleId == RuleIds.rule(2) && about in shareFixed)
                )
        }
    }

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
                spec.raceDate,
                requestedStartDate = spec.startDate,
                distanceUnit = spec.distanceUnit,
            )
        return planChecks(analysed, today, spec.runsPerWeek, spec.volumeCeiling, spec.raceDate, spec.basis, plan.intent)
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
        // Unconsolidated, so a long run a week card also cuts still fails rule 2's check (review COR-W7).
        val byRule =
            analyse(
                planInput(plan, today, runsPerWeek, ceiling, raceDate, basis, basis, intent),
                consolidated = false,
            ).filterNot { it.ruleId == RuleIds.rule(9) && it.targetKind in setOf(WorkoutKind.QUALITY, WorkoutKind.RACE) }
                .groupBy { it.ruleId }
        return Rule.entries
            .filter { it.checks(plan.method.id, intent.planType) }
            .map { rule -> RuleCheck(rule, byRule[rule.id]?.firstOrNull(), checkNotNull(rule.checkName(intent))) }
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
            .filter { draft -> draft.target.let { it == null || it.date >= today } }
            .forEach { draft ->
                val rule = Rule.of(draft.ruleId)?.takeIf { it in checked } ?: return@forEach
                val finding = PlanFinding(rule, (draft.target?.date ?: draft.date)?.let(::mondayOnOrBefore))
                val workouts = targets.getOrPut(finding) { mutableMapOf() }
                draft.about?.let { workouts[it.workout.id] = it.date }
                draft.edits.forEach { workouts[it.run.workout.id] = it.run.date }
                draft.problem?.let { problems.getOrPut(finding) { linkedSetOf() } += it }
                reasons.getOrPut(finding) { linkedSetOf() } += draft.finding ?: draft.reason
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
        val report = activeInjury(input)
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
                PlanDeviations.acknowledges(live, it, about?.workout?.id, about?.date ?: draft.date, input.planIntent)
            } == true
        }
    }

    /**
     * An unresolved RunningCoach report, or a legacy UNAVAILABLE SICK or INJURED span, covering today is active (AC 32,
     * AC 17); a resolved report is excluded even when its inclusive last day is today. Holidays and away periods never
     * count (AC 38).
     */
    fun activeInjury(input: AnalysisInput): InjuryReport? = injuryReports(input).filter { it.active }.maxByOrNull { it.startDate }

    private fun injuryReports(input: AnalysisInput): List<InjuryReport> {
        val calendar = calendarReports(input)
        return mergeInjuryReports(input.injuryReports, calendar)
    }

    private fun calendarReports(input: AnalysisInput): List<InjuryReport> =
        input.calendarSpans.mapNotNull { span ->
            when {
                span.injuryReportEvent && span.first <= input.today ->
                    InjuryReport(
                        span.first,
                        span.name,
                        span.injuryResolvedOn,
                        fromCalendar = true,
                        calendarEventId = span.eventId,
                    )
                span.stopsTraining && span.covers(input.today) ->
                    InjuryReport(span.first, span.name, resolvedOn = null, fromCalendar = true, calendarEventId = span.eventId)
                else -> null
            }
        }

    /** A draft's edit of [target] to [afterSteps], in the analysed [plan]. */
    private class Targeted(
        val target: ClassifiedWorkout,
        val afterSteps: List<StepNode>,
        val plan: AnalysedPlan,
    )

    private fun suggestion(
        draft: RuleDraft,
        input: AnalysisInput,
        calendar: Boolean = false,
    ): Suggestion {
        if (draft.edits.isNotEmpty()) return weekSuggestion(draft, input, calendar)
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
        val action = draft.action ?: target?.let { if (calendar) SuggestionAction.CalendarEdit else SuggestionAction.WorkoutEdit }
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
                // A calendar workout has no plan labels to trust: it is written once its own text can be edited exactly.
                SuggestionAction.CalendarEdit -> edited != null
                // A week card's writability is its edits' ([weekSuggestion]); one without edits is advice.
                SuggestionAction.TrimWeek -> false
            }
        return Suggestion(
            ruleId = draft.ruleId,
            reason = draft.reason,
            citation = draft.citation,
            targetWorkoutId = target?.workout?.id,
            targetDate = target?.date,
            groupId = draft.groupKey?.let { "${draft.ruleId}|$it" },
            writable = writable,
            before = panes?.first ?: before,
            after = panes?.second ?: after,
            currentValue = draft.currentValue,
            proposedValue = draft.proposedValue,
            // A calendar event's id is kept apart from a plan workout's with the same number.
            fingerprint =
                fingerprint(
                    draft.ruleId,
                    target?.workout?.id,
                    stableText,
                    draft.comparedValues + listOfNotNull(CALENDAR_FINGERPRINT.takeIf { calendar }),
                ),
            action = action,
            threshold = draft.threshold,
            targetKind = target?.kind ?: draft.subject?.kind,
            afterVolume = targeted?.let { runningVolume(it.plan, it.target, it.afterSteps) },
            volumeUnit = method?.volumeUnit?.takeIf { after != null },
            change = (draft.change ?: Rule.of(draft.ruleId)?.change).takeIf { after != null },
            planDiff = draft.planDiff,
            notes = draft.notes + PlanDeviations.droppedNotes(droppedDeviations(action, target, input).takeIf { writable }.orEmpty()),
            advisoryReason =
                input.revisable.reason.takeIf { action is SuggestionAction.ReviseForAway }
                    ?: CALENDAR_UNWRITABLE.takeIf { action == SuggestionAction.CalendarEdit && !writable },
            walksCounted = targeted?.plan?.walksCounted ?: false,
            problem = draft.problem,
            calendarWorkout = calendar,
            title = draft.title,
            subjectWorkoutId = draft.about?.workout?.id,
            subjectDate = target?.date ?: draft.date ?: draft.subject?.date,
            findingText = draft.finding,
        )
    }

    /**
     * Rule 1's week card from [draft] (DOMAIN "§6 rule 1"): each of its [RuleDraft.edits] as a [WeekEdit], writable when
     * its edit can be written exactly and, on a plan, the plan's method is known and its workouts labelled, as a single
     * workout edit is; the card is writable while any is. Its diff rows name each workout's cut, and its notes the ones the
     * athlete must make and what the week comes to without them. Its fingerprint hashes every edit, so a change to any
     * brings a rejected card back.
     */
    private fun weekSuggestion(
        draft: RuleDraft,
        input: AnalysisInput,
        calendar: Boolean,
    ): Suggestion {
        val plan = checkNotNull(input.plan) { "A week card comes from the analysed plan" }
        val unit = plan.distanceUnit
        val v = { x: Double -> formatVolume(plan.method, x, unit) }
        val planWritable = calendar || (input.methodKnown && input.fullyLabelled)
        val shown = { x: Double -> shownVolume(plan.method, unit, x) }
        val built =
            draft.edits.map { cut ->
                val edit = editedWorkout(cut.run, cut.steps, plan.method, unit)
                val stable = edit.written ?: stepsText(cut.steps, unit)
                WeekEdit(
                    workoutId = cut.run.workout.id,
                    date = cut.run.date,
                    kind = cut.run.kind,
                    before = snapshot(cut.run.workout),
                    after = WorkoutSnapshot(edit.name, cut.steps, edit.text),
                    cut = cut.cut,
                    volumeAfter = cut.run.volume - cut.cut,
                    volumeUnit = plan.method.volumeUnit,
                    writable = edit.written != null && planWritable,
                    // Each row's figures as shown, its cut their difference, so the rows add up as the reason's do.
                    shownCut = shown(cut.run.volume) - shown(cut.run.volume - cut.cut),
                ) to "${cut.run.workout.id}:$stable"
            }
        val edits = built.map { it.first }
        // A spike card moves what it cuts onto other runs, so it is written whole or not at all: never its additions alone.
        val whole = draft.ruleId == RuleIds.rule(9)
        val writable = if (whole) edits.all { it.writable } else edits.any { it.writable }
        val volumes = draft.edits.associate { it.run.workout.id to it.run.volume }
        val shownCut = { e: WeekEdit -> e.shownCut }
        // A cut as its row shows it, −, or + for volume a spike card moves onto an easy run.
        val signed = { cut: Double -> if (cut < 0.0) "+${v(-cut)}" else "−${v(cut)}" }
        val rows =
            edits.map { e ->
                val yourself = if (e.writable) "" else ", yourself"
                PlanDiffLine(
                    "${formatShortDate(e.date)} · ${e.before.name}",
                    v(volumes.getValue(e.workoutId)),
                    "${v(e.volumeAfter)} (${signed(shownCut(e))}$yourself)",
                )
            }
        val byHand = edits.filterNot { it.writable }
        val names = byHand.joinToString("; ") { "${formatShortDate(it.date)} ${it.before.name}, ${signed(shownCut(it))}" }
        val these = if (byHand.size == 1) "this one" else "these"
        val handNotes =
            when {
                byHand.isEmpty() -> emptyList()
                whole ->
                    listOf(
                        "RunningCoach can't rewrite $these exactly: $names. Accept can't write the card whole, so make " +
                            "every change in the table yourself in intervals.icu.",
                    )
                !writable -> emptyList()
                else ->
                    listOf(
                        "RunningCoach can't rewrite $these exactly, so make ${if (byHand.size == 1) "it" else "them"} " +
                            "yourself in intervals.icu: $names. Accept applies the rest, ${v(byHand.sumOf(shownCut))} short " +
                            "of the full cut until you do.",
                    )
            }
        val dropped =
            if (calendar || !writable) {
                emptyList()
            } else {
                val live = PlanDeviations.live(input.acceptedDeviations, plan)
                edits.filter { it.writable }.flatMap { PlanDeviations.involving(live, it.workoutId) }.distinct()
            }
        return Suggestion(
            ruleId = draft.ruleId,
            reason = draft.reason,
            citation = draft.citation,
            targetWorkoutId = null,
            targetDate = null,
            groupId = draft.groupKey?.let { "${draft.ruleId}|$it" },
            writable = writable,
            before = null,
            after = null,
            currentValue = null,
            proposedValue = null,
            fingerprint =
                fingerprint(
                    draft.ruleId,
                    null,
                    built.joinToString("\n") { it.second },
                    draft.comparedValues + listOfNotNull(CALENDAR_FINGERPRINT.takeIf { calendar }),
                ),
            action = draft.action,
            planDiff = rows,
            notes = draft.notes + handNotes + PlanDeviations.droppedNotes(dropped),
            advisoryReason = CALENDAR_UNWRITABLE.takeIf { calendar && !writable },
            walksCounted = plan.walksCounted,
            problem = draft.problem,
            calendarWorkout = calendar,
            title = draft.title,
            weekEdits = edits,
            subjectDate = draft.date,
            findingText = draft.finding,
        )
    }

    /** What a calendar suggestion's fingerprint also hashes, so it never matches a plan workout's suggestion. */
    private const val CALENDAR_FINGERPRINT = "calendar event"

    /** Why a calendar workout's edit is advisory: its text cannot be rewritten as it reads (DOMAIN "Calendar workouts"). */
    const val CALENDAR_UNWRITABLE =
        "RunningCoach can't rewrite this calendar workout's text exactly, so it won't change it; edit it in intervals.icu"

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
                        plan.workouts.map { it.workout to it.date },
                        action.ops,
                        first.minus(1, DateTimeUnit.DAY),
                        mondayOnOrBefore(first),
                    )
                PlanDeviations.carry(input.acceptedDeviations, plan, revised).dropped.filter { it.date >= first }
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
