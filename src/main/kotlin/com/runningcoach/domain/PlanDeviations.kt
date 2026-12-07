package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

object PlanDeviations {
    /** The most characters a deviation's reason holds (move SPEC AC 66). */
    const val MAX_REASON_LENGTH = 200

    /** [reason] as it is stored: trimmed, and at most [MAX_REASON_LENGTH] characters. */
    fun storedReason(reason: String): String = reason.trim().take(MAX_REASON_LENGTH)

    /** A revision preview's line for [deviation], which it drops (move SPEC AC 150–152). */
    fun droppedNote(deviation: AcceptedDeviation): String =
        "Dropped accepted deviation: ${Rule.problemOf(deviation.label)} — ${deviation.reason}"

    /**
     * The reason a deleted workout's findings are accepted with (availability SPEC AC 110); no preview lists one it drops,
     * as the user gave it no reason ([droppedNotes], AC 117).
     */
    const val DELETION_REASON = "Deleted workout"

    /** A revision preview's lines for [dropped], the deviations it drops, but those accepted for a deleted workout. */
    fun droppedNotes(dropped: List<AcceptedDeviation>): List<String> = dropped.filter { it.reason != DELETION_REASON }.map(::droppedNote)

    /** A move preview's line for [deviation], which lapses as its session moves to another date (move SPEC AC 126). */
    fun lapsedNote(deviation: AcceptedDeviation): String =
        "Accepted deviation \"${Rule.problemOf(deviation.label)} — ${deviation.reason}\" no longer applies on the new date"

    /** Those of [deviations] whose workouts are all still on the dates stored for them in [plan]; the rest have lapsed (AC 126). */
    fun live(
        deviations: List<AcceptedDeviation>,
        plan: AnalysedPlan,
    ): List<AcceptedDeviation> = live(deviations, plan.workouts.associate { it.workout.id to it.date })

    /**
     * Those of [deviations] each workout of which ([AcceptedDeviation.involved]) is on its stored date by [dates], workout
     * id to date; one any of whose workouts left its date has lapsed, and applies again once it returns (AC 126).
     */
    fun live(
        deviations: List<AcceptedDeviation>,
        dates: Map<Long, LocalDate>,
    ): List<AcceptedDeviation> = AcceptedDeviations.live(deviations, dates.mapValues { it.value.toKotlinLocalDate() })

    /** Those of [deviations] that involve workout [workoutId], which an edit rewriting it drops (AC 150, 152). */
    fun involving(
        deviations: List<AcceptedDeviation>,
        workoutId: Long?,
    ): List<AcceptedDeviation> = deviations.filter { workoutId != null && workoutId in it.involved }

    /**
     * Whether one of [live], deviations that apply, acknowledges a finding of [rule] about the workout [workoutId] dated
     * [date] (move SPEC AC 120–125, 145): rule 1's for any workout of the deviation's week, the others' for the workouts
     * it covers ([AcceptedDeviation.covered]) only, each by the labels that answer for it. A plan-check finding about no
     * workout (rule 5's, on the plan as a whole) is acknowledged by one of its rule's that targets none, for the same
     * week, or for none when the finding has none (availability AC 110, COR-2). Rule 5's is acknowledged only by a
     * deviation named exactly as the check of the plan's [intent] is, its own taper's, never another's (RR-2). A finding
     * of any other rule is never acknowledged.
     */
    fun acknowledges(
        live: List<AcceptedDeviation>,
        rule: Rule,
        workoutId: Long?,
        date: LocalDate?,
        intent: PlanIntent? = null,
    ): Boolean =
        live.any { d ->
            answersFor(rule, d.label, intent) &&
                when {
                    rule == Rule.R1 ->
                        date != null &&
                            mondayOnOrBefore(date.toKotlinLocalDate()) == (d.weekMonday ?: mondayOnOrBefore(d.date))
                    workoutId != null -> workoutId in d.covered
                    else ->
                        rule.checkName != null &&
                            d.targets.isEmpty() &&
                            d.weekMonday == date?.toKotlinLocalDate()?.let(::mondayOnOrBefore)
                }
        }

    /**
     * Whether a move violation labelled [label], once accepted, answers for [rule]'s findings: its own check (rule 5's
     * as the plan of [intent] names it), and the move's own checks of the same kind; an unavailable day answers only for
     * an Away card, a limited day only for a Limited one.
     */
    private fun answersFor(
        rule: Rule,
        label: String,
        intent: PlanIntent?,
    ): Boolean =
        when (rule) {
            Rule.R1, Rule.R2, Rule.R3, Rule.R6 -> label == rule.checkName
            Rule.R4 -> label == rule.checkName || label == MoveCheck.RACE_TAPER
            Rule.R5 -> intent != null && label == rule.checkName(intent)
            Rule.AWAY -> label == MoveCheck.UNAVAILABLE_DAY
            Rule.LIMITED -> label == MoveCheck.LIMITED_DAY
            else -> false
        }

    /**
     * [plan]'s live [deviations] through a revision to [revised]: a deviation goes with its sessions when revised workouts
     * hold each unchanged, on the same date with the same name and description, whose steps, classification and volume
     * follow from them; a new workout id alone changes nothing (AC 147–149). A plan-wide one, rule 5's, whose sessions
     * stand for no finding of their own, goes only while [keepsPlanCheck] holds for its label, so a revision that changes
     * the plan's intent or check drops it (RR-2). Every other live one is dropped (AC 150–152).
     */
    fun carry(
        deviations: List<AcceptedDeviation>,
        plan: AnalysedPlan,
        revised: List<FolderWorkout>,
        keepsPlanCheck: (label: String) -> Boolean = { true },
    ): DeviationCarry =
        carryDeviations(
            deviations,
            plan.workouts.associate { it.workout.id to (it.workout to it.date.toKotlinLocalDate()) },
            revised,
        ) { label -> !Rule.namesPeakCheck(label) || keepsPlanCheck(label) }
}
