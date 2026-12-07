package com.runningcoach.domain

import java.time.LocalDate

/** What a rule proposes for its target workout; a suggestion's title names it with a verb (SPEC AC 117). */
enum class ProposedChange {
    /** Shorten an easy run as one of a week's cut runs, to a volume. */
    TRIM,

    /** Shorten a run, to a volume. */
    SHORTEN,

    /** Make a run easier, to a volume. */
    EASE,

    /** Make a quality session lighter, to the session the after workout names. */
    EASE_SESSION,

    /** Run a session at T pace instead. */
    RUN_AT_T,

    /** Run a session as easy running instead. */
    RUN_EASY,

    /** Drop a run's hill sprints. */
    DROP_HILLS,

    /** Run a workout at the athlete's current paces. */
    REPACE,
}

// Rule 5's check name around its peak: before the taper, or how many weeks out (Rule.checkName).
private const val PEAK_START = "Volume peaks"
private const val PEAK_END = ", then falls every week"

/** The notice on an advisory workout edit: where its change can be made instead (SU-6). */
const val WORKOUT_ADVISORY_NOTICE = "Advisory only: RunningCoach will not write this change; make it in intervals.icu to apply it."

/**
 * Every rule a suggestion can come from, in display order (AC 29), with what each one means to the screens: its
 * category tag (SPEC AC 120), the [change] its targeted suggestions propose unless the rule names another on the draft,
 * the plan-preview check it answers for when it judges a plan's own shape ([checkName], SPEC AC 115), the problem a
 * warning names when a plan fails that check ([violation]: the check name says what passes), the methods it holds for,
 * the plan types whose checks show it ([planTypes]), the notice on its advisory cards and the [label] a card's meta line
 * names it by. A new rule, or a method or plan type a rule holds for, is one entry here.
 */
enum class Rule(
    val id: String,
    val category: String,
    val change: ProposedChange?,
    val checkName: String? = null,
    val methods: Set<MethodId> = MethodId.entries.toSet(),
    val planTypes: Set<PlanType> = PlanType.entries.toSet(),
    val advisoryNotice: String = WORKOUT_ADVISORY_NOTICE,
    val label: String = id,
    val violation: String? = null,
) {
    INJURY_CONFIRM(RuleIds.INJURY_CONFIRM, "Injury", null),
    R8(RuleIds.rule(8), "Injury", ProposedChange.SHORTEN),
    R0(RuleIds.rule(0), "Layoff", ProposedChange.EASE),
    AWAY(RuleIds.AWAY, "Away", null, label = "Away period"),
    LIMITED(RuleIds.LIMITED, "Limited", ProposedChange.EASE, label = "Limited day"),
    REALIGN(RuleIds.REALIGN, "Realign", null, label = "Realign"),

    // Rule 1's violation, for a warning that cannot say which limit was broken; each draft names its own (RuleDraft.problem).
    R1(
        RuleIds.rule(1),
        "Volume",
        ProposedChange.TRIM,
        "Weekly volume within the ceiling and the safe build rate",
        violation = "Weekly volume above its limits",
    ),
    R2(
        RuleIds.rule(2),
        "Long run",
        ProposedChange.SHORTEN,
        "Long run within its share of each week",
        violation = "Long run over its share of the week",
    ),
    R3(
        RuleIds.rule(3),
        "Quality",
        ProposedChange.EASE_SESSION,
        "Quality sessions within their zone caps",
        violation = "Quality sessions over their zone caps",
    ),
    R4(
        RuleIds.rule(4),
        "Quality",
        ProposedChange.RUN_AT_T,
        "No interval work in the three weeks before race week",
        methods = setOf(MethodId.DANIELS),
        planTypes = setOf(PlanType.RACE),
        violation = "Interval work in the three weeks before race week",
    ),
    R5(
        RuleIds.rule(5),
        "Volume",
        null,
        "$PEAK_START before the taper$PEAK_END",
        methods = setOf(MethodId.DANIELS),
        planTypes = setOf(PlanType.RACE),
        violation = "Volume does not peak before the taper, then fall",
    ),
    R6(
        RuleIds.rule(6),
        "Quality",
        ProposedChange.RUN_EASY,
        "No more quality sessions than the week allows",
        violation = "More quality sessions than the week allows",
    ),
    R7(RuleIds.rule(7), "Injury", ProposedChange.DROP_HILLS),

    // The calendar workout checks (DOMAIN "Calendar workouts"): no plan's shape, so no plan check.
    HARD_DAYS(RuleIds.HARD_DAYS, "Quality", ProposedChange.RUN_EASY, label = "Back-to-back hard days"),
    PACE(RuleIds.PACE, "Pace", ProposedChange.REPACE, label = "Pace for current fitness"),
    THRESHOLD(
        RuleIds.THRESHOLD,
        "Threshold",
        null,
        advisoryNotice = "Advisory only: change the fitness anchor on the Plan page to apply it.",
        label = "Threshold setting",
    ),
    ;

    /** Whether this rule holds for plans of [method]; a rule that does not would pass them by having nothing to judge. */
    fun appliesTo(method: MethodId): Boolean = method in methods

    /**
     * The name of this rule's check ([checkName]) on a plan of [intent]: rule 5's says how many weeks before race week the
     * plan's taper puts its peak.
     */
    fun checkName(intent: PlanIntent): String? =
        when (this) {
            R5 -> "$PEAK_START ${countOf(intent.peakWeeksBeforeRace, "week")} out$PEAK_END"
            else -> checkName
        }

    /** The problem a plan of [intent] failing this rule's check has ([violation]), as [checkName] names the check. */
    fun violation(intent: PlanIntent): String? =
        when (this) {
            R5 -> "Volume does not peak ${countOf(intent.peakWeeksBeforeRace, "week")} out, then fall"
            else -> violation
        }

    /** Whether a plan of [method] and [type] is checked by this rule: it has a [checkName] and holds for both. */
    fun checks(
        method: MethodId,
        type: PlanType,
    ): Boolean = checkName != null && appliesTo(method) && type in planTypes

    companion object {
        private val byId = entries.associateBy { it.id }

        /** The rule with [id]. */
        fun of(id: String): Rule? = byId[id]

        /** Whether a stored violation [label] is rule 5's check, under any taper's name ([checkName]). */
        fun namesPeakCheck(label: String): Boolean = label.startsWith(PEAK_START) && label.endsWith(PEAK_END)

        /**
         * The problem a stored violation [label] names (user feedback 2026-12-05): a rule's check name as that rule's
         * [violation], rule 5's for its own taper as [violation] of that intent words it, so a receipt reads as the move
         * preview's tag did (QA-22); any other label, a move's own check, already names one and is kept.
         */
        fun problemOf(label: String): String {
            // Rule 5's label names its taper ("… 1 week out …"), and its problem keeps it, as the preview's tag did (QA-22).
            if (namesPeakCheck(label)) {
                return "Volume does not peak${label.removePrefix(PEAK_START).removeSuffix(PEAK_END)}, then fall"
            }
            return entries.firstOrNull { it.checkName == label }?.violation ?: label
        }
    }
}

/**
 * One plan-shape rule's verdict on a plan: [finding] is its first suggestion, null when the plan passes it; [name] is
 * the check's name on that plan ([Rule.checkName]).
 */
data class RuleCheck(
    val rule: Rule,
    val finding: Suggestion?,
    val name: String,
)

/**
 * One finding of a plan-shape [rule] (`RulesEngine.planFindings`): the Monday of the week it is in, null for a finding on
 * the plan as a whole (rule 5's peak and taper).
 */
data class PlanFinding(
    val rule: Rule,
    val weekMonday: LocalDate?,
)

/**
 * What a [PlanFinding]'s suggestions say beyond its rule and week: the [workouts] they are about, workout id to date,
 * and the [problems] they name (`RuleDraft.problem`), in the order found; none where the rule's [Rule.violation] says it;
 * and their [reasons], the figures behind them, distinct, in the order found (QA-22).
 */
data class FindingDetail(
    val workouts: Map<Long, LocalDate>,
    val problems: Set<String>,
    val reasons: List<String> = emptyList(),
)
