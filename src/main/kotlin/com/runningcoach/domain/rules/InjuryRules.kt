package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.INJURY_NIGGLE_THRESHOLD
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.leaves
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.format.TextStyle
import java.util.Locale

/** `R/AGENTS.md` §6 rule 8 (symptoms override everything), its wellness confirm prompt, and rule 7 (hill sprints). */
internal object InjuryRules {
    // intervals.icu's wellness field for the 1–4 injury score.
    private const val INJURY_FIELD = "injury"

    // A report covers its start day and the six after it.
    private const val REPORT_WINDOW_DAYS = 6L

    // How recent a wellness injury score must be to prompt a report.
    private const val CONFIRM_WINDOW_DAYS = 3L

    // How far back a completed hill-sprint workout can explain a next-morning niggle.
    private const val HILL_LOOKBACK_DAYS = 14L

    private val DAY_ORDINALS =
        listOf(
            "first",
            "second",
            "third",
            "fourth",
            "fifth",
            "sixth",
            "seventh",
            "eighth",
            "ninth",
            "tenth",
            "eleventh",
            "twelfth",
            "thirteenth",
            "fourteenth",
            "fifteenth",
            "sixteenth",
            "seventeenth",
            "eighteenth",
            "nineteenth",
            "twentieth",
            "twenty first",
            "twenty second",
            "twenty third",
            "twenty fourth",
            "twenty fifth",
            "twenty sixth",
            "twenty seventh",
            "twenty eighth",
            "twenty ninth",
            "thirtieth",
            "thirty first",
        )

    // The marker step takes at most this share of the step it is split from.
    private const val MAX_MARKER_SHARE = 0.5

    // Ends a rule 8 reason driven by a calendar span rather than an in-app report.
    private const val CALENDAR_SOURCE = " (from your intervals.icu calendar)"

    private const val SYMPTOMS_CITATION =
        "Copeland, The Norwegian Singles Method ch. 7 (train around a niggle, never through it); " +
            "Hudson & Fitzgerald, Run Faster from the 5K to the Marathon (hill sprints are the first thing to drop)"
    private const val HILLS_CITATION =
        "Hudson & Fitzgerald, Run Faster from the 5K to the Marathon (hill sprints for injury-prone runners); " +
            "Copeland, The Norwegian Singles Method ch. 7 (back off when a niggle appears)"

    /**
     * Rule 8 for [report]: in its week (from today at the earliest) each quality session becomes easy running of equal
     * duration (AC 32) and hill sprints go while strides stay (AC 34); the first long run from then on loses the
     * method's injury cut (AC 33). One draft per changed workout, all in one group.
     */
    fun rule8(
        input: AnalysisInput,
        report: InjuryReport,
    ): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val reportStart = report.startDate.toJavaLocalDate()
        val from = maxOf(input.today.toJavaLocalDate(), reportStart)
        val to = reportStart.plusDays(REPORT_WINDOW_DAYS)
        // An accepted cut leaves a step marked with this report's start in the plan, so the report never cuts a long
        // run twice, even when the cut run stops being the week's long run and another one takes its place.
        val marker = cutLabel(report)
        val alreadyCut =
            plan.workouts.any { w ->
                w.date >= reportStart.toKotlinLocalDate() &&
                    w.workout.doc
                        ?.leaves()
                        .orEmpty()
                        .any { it.hasLabel(marker) }
            }
        val firstLong =
            plan.workouts
                .filter { !alreadyCut && it.kind == WorkoutKind.LONG && it.date >= from.toKotlinLocalDate() }
                .minWithOrNull(compareBy({ it.date }, { it.workout.id }))
        val longCut = plan.method.injuryLongRunCut
        return plan.workouts.flatMap { workout ->
            // An unread long run cannot be edited, but it still owes the cut: say so rather than skip it.
            var steps =
                workout.workout.doc?.steps
                    ?: return@flatMap listOfNotNull(if (workout == firstLong) longCutAdvisory(plan, report, workout, longCut) else null)
            val actions = mutableListOf<String>()
            // The title names the change: easy running for a session, else the cut, else dropped hills.
            var change: ProposedChange? = null
            val inWindow = workout.date in from.toKotlinLocalDate()..to.toKotlinLocalDate()
            if (inWindow && workout.kind == WorkoutKind.QUALITY) {
                steps = listOf(easyOfEqualDuration(plan, workout))
                actions += "the quality session becomes easy running of the same duration"
                change = ProposedChange.RUN_EASY
            } else if (inWindow && workout.hasHillSprints) {
                steps = withoutHills(plan, steps)
                actions += "hill sprints are dropped, strides kept"
                change = ProposedChange.DROP_HILLS
            }
            var cutAdvisory: RuleDraft? = null
            if (workout == firstLong) {
                // The method's cut, never taking the run below the shortest easy run.
                val cut = minOf(longCut, workout.volume - plan.method.easyRunMinimum)
                // Only top-level easy running shrinks, and some of it must stay to carry the marker; a partial cut
                // would mark the report as handled, so a run that cannot lose the whole cut gets an advisory instead.
                val cutSteps = if (cut > 0 && cut < easyVolume(plan, steps) - VOLUME_EPSILON) shortened(plan, workout, steps, cut) else null
                if (cutSteps != null) {
                    steps = withCutMarker(plan, cutSteps, marker)
                    actions +=
                        "the long run is cut by ${formatVolume(plan.method, cut, plan.distanceUnit)} to " +
                        formatVolume(plan.method, runningVolume(plan, workout, steps), plan.distanceUnit)
                    change = ProposedChange.SHORTEN
                } else if (cut > 0) {
                    cutAdvisory = longCutAdvisory(plan, report, workout, cut)
                }
            }
            if (actions.isEmpty()) return@flatMap listOfNotNull(cutAdvisory)
            listOfNotNull(cutAdvisory) +
                RuleDraft(
                    ruleId = RuleIds.rule(8),
                    reason =
                        sourced(
                            report,
                            "Injury reported from ${formatShortDate(report.startDate.toJavaLocalDate())}: " +
                                "${actions.joinToString("; ")}. Do not train through symptoms.",
                        ),
                    citation = SYMPTOMS_CITATION,
                    target = workout,
                    afterSteps = steps,
                    currentValue = null,
                    proposedValue = null,
                    groupKey = report.startDate.toString(),
                    comparedValues = listOf(report.startDate.toString(), formatVolume(plan.method, longCut, plan.distanceUnit)),
                    change = change,
                )
        }
    }

    /**
     * Rule 8's long-run cut as advice, for a long run whose top-level easy running cannot lose [cut] or whose steps
     * could not be read (AC 33).
     */
    private fun longCutAdvisory(
        plan: AnalysedPlan,
        report: InjuryReport,
        long: ClassifiedWorkout,
        cut: Double,
    ): RuleDraft {
        val method = plan.method
        val readable = long.workout.doc != null
        val why = if (readable) "too little of it is plain easy running to cut here" else "its steps could not be read"
        return RuleDraft(
            ruleId = RuleIds.rule(8),
            reason =
                sourced(
                    report,
                    "Injury reported from ${formatShortDate(report.startDate.toJavaLocalDate())}: the long run on " +
                        "${formatShortDate(
                            long.date.toJavaLocalDate(),
                        )} should be ${formatVolume(method, cut, plan.distanceUnit)} shorter, but $why: " +
                        "shorten it by hand, repeats included. Do not train through symptoms.",
                ),
            citation = SYMPTOMS_CITATION,
            target = null,
            afterSteps = null,
            currentValue =
                if (readable) {
                    "long run ${formatVolume(
                        method,
                        long.volume,
                        plan.distanceUnit,
                    )} on ${formatShortDate(long.date.toJavaLocalDate())}"
                } else {
                    "long run on ${formatShortDate(long.date.toJavaLocalDate())}, steps not read"
                },
            proposedValue =
                if (readable) {
                    "long run at most ${formatVolume(
                        method,
                        long.volume - cut,
                        plan.distanceUnit,
                    )}"
                } else {
                    "long run ${formatVolume(method, cut, plan.distanceUnit)} shorter"
                },
            groupKey = report.startDate.toString(),
            comparedValues =
                listOf(
                    report.startDate.toString(),
                    long.workout.id.toString(),
                    formatVolume(method, long.volume, plan.distanceUnit),
                    formatVolume(method, cut, plan.distanceUnit),
                ),
        )
    }

    /** [reason], naming the calendar as its source when [report] is a calendar span (AC 32). */
    private fun sourced(
        report: InjuryReport,
        reason: String,
    ): String = if (report.fromCalendar) "$reason$CALENDAR_SOURCE" else reason

    /**
     * One advisory when the latest wellness injury score is from the last three days and at least
     * [INJURY_NIGGLE_THRESHOLD], prompting an injury report (AC 35-37).
     */
    fun confirm(input: AnalysisInput): List<RuleDraft> {
        val latest =
            input.wellness
                .filter { it.date <= input.today && INJURY_FIELD in it.values }
                .maxByOrNull { it.date } ?: return emptyList()
        val score = latest.values.getValue(INJURY_FIELD)
        val latestDate = latest.date.toJavaLocalDate()
        if (latestDate < input.today.toJavaLocalDate().minusDays(CONFIRM_WINDOW_DAYS) || score < INJURY_NIGGLE_THRESHOLD) return emptyList()
        return listOf(
            RuleDraft(
                ruleId = RuleIds.INJURY_CONFIRM,
                reason =
                    "Wellness on ${formatShortDate(latestDate)} scores injury ${formatDecimal(score)}. " +
                        "If something hurts, report it so the plan cuts to easy running until it settles.",
                citation = SYMPTOMS_CITATION,
                target = null,
                afterSteps = null,
                currentValue = "injury ${formatDecimal(score)} on ${formatShortDate(latestDate)}, no injury reported",
                proposedValue = "report the injury",
                groupKey = null,
                comparedValues = listOf(latest.date.toString(), formatDecimal(score)),
            ),
        )
    }

    /**
     * Rule 7: when the morning after a hill-sprint workout completed in the last two weeks scores injury at least
     * [INJURY_NIGGLE_THRESHOLD], every workout from today with hill sprints drops them and keeps its strides (AC 60).
     */
    fun rule7(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val byId = plan.workouts.associateBy { it.workout.id }
        val injuryByDate = input.wellness.mapNotNull { r -> r.values[INJURY_FIELD]?.let { r.date.toJavaLocalDate() to it } }.toMap()
        val trigger =
            input.completedWorkouts
                .filter {
                    it.date.toJavaLocalDate() in
                        input.today.toJavaLocalDate().minusDays(HILL_LOOKBACK_DAYS)..input.today.toJavaLocalDate()
                }.filter { byId[it.workoutId]?.hasHillSprints == true }
                .filter { (injuryByDate[it.date.toJavaLocalDate().plusDays(1)] ?: 0.0) >= INJURY_NIGGLE_THRESHOLD }
                .maxWithOrNull(compareBy({ it.date }, { it.workoutId })) ?: return emptyList()
        val score = formatDecimal(injuryByDate.getValue(trigger.date.toJavaLocalDate().plusDays(1)))
        return plan.workouts
            .filter { it.date >= input.today && it.hasHillSprints }
            .mapNotNull { workout ->
                val steps = workout.workout.doc?.steps ?: return@mapNotNull null
                RuleDraft(
                    ruleId = RuleIds.rule(7),
                    reason =
                        "Injury scored $score the morning after hill sprints on ${formatShortDate(trigger.date.toJavaLocalDate())}: " +
                            "drop the hill sprints and keep the strides.",
                    citation = HILLS_CITATION,
                    target = workout,
                    afterSteps = withoutHills(plan, steps),
                    currentValue = null,
                    proposedValue = null,
                    groupKey = trigger.date.toString(),
                    comparedValues = listOf(trigger.date.toString(), trigger.workoutId.toString(), score),
                )
            }
    }

    /**
     * [steps] with the end of their last easy step split off under [label] (at most the method's shortest easy run, at
     * most half the step), both parts at amounts the encoder writes as they are. Volume, pace, title and kind stay;
     * only the label marks the cut as applied.
     */
    private fun withCutMarker(
        plan: AnalysedPlan,
        steps: List<StepNode>,
        label: String,
    ): List<StepNode> {
        val i = steps.indexOfLast { it is LeafStep && WorkoutClassifier.leafZone(it) == Zone.E }
        val leaf = steps.getOrNull(i) as? LeafStep ?: return steps
        val amount = WrittenAmount.of(plan, leaf)
        val split =
            if (amount == null) {
                listOf(leaf.copy(label = label))
            } else {
                val share = minOf(MAX_MARKER_SHARE, plan.method.easyRunMinimum / amount.volume)
                val marker = amount.nearest(amount.own * share)
                listOf(amount.withOwn(amount.own - marker), amount.withOwn(marker).copy(label = label))
            }
        return steps.subList(0, i) + split + steps.subList(i + 1, steps.size)
    }

    /** The marker label for [report]'s long-run cut: `injury cut march first` for a report from 1 March. */
    private fun cutLabel(report: InjuryReport): String {
        val month =
            report.startDate
                .toJavaLocalDate()
                .month
                .getDisplayName(TextStyle.FULL, Locale.ENGLISH)
                .lowercase(Locale.ENGLISH)
        return "${WorkoutClassifier.INJURY_CUT_LABEL} $month ${DAY_ORDINALS[report.startDate.dayOfMonth - 1]}"
    }

    /** [steps] without hill steps, and without repeat blocks left holding only recovery; stride steps stay. */
    private fun withoutHills(
        plan: AnalysedPlan,
        steps: List<StepNode>,
    ): List<StepNode> {
        fun isHill(leaf: LeafStep) = WorkoutClassifier.leafZone(leaf) == Zone.HILL
        return steps.mapNotNull { node ->
            when (node) {
                is LeafStep -> node.takeUnless(::isHill)
                is RepeatBlock -> {
                    val kept = node.steps.filterNot(::isHill)
                    when {
                        kept.size == node.steps.size -> node
                        kept.all { WorkoutClassifier.leafZone(it) == Zone.REST } -> null
                        else -> node.copy(steps = kept)
                    }
                }
            }
        }
    }
}
