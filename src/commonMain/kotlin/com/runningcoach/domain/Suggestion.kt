package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * One coaching suggestion. A targeted suggestion names [targetWorkoutId] and shows [before]/[after]; an untargeted one
 * states [currentValue]/[proposedValue]. [action] is what accepting it does, null when there is nothing to accept, and
 * only a [writable] suggestion can be accepted (a workout edit that cannot be written is advisory). Suggestions sharing
 * a [groupId] come from one rule action spanning several workouts. [threshold] is what a threshold card rests on, shown
 * on the card. [targetKind] is the target's classified kind, else the kind of the workout an advisory is about, null
 * without either. With a proposed workout,
 * [afterVolume] is its running outside repeat blocks, the figure its derived title leads with, in [volumeUnit], the
 * analysed plan method's, measured as the plan's own rules measure it, walks counted when [walksCounted] (COR-1); [change]
 * is the edit it makes. All three are null without one. [problem] is the specific limit the suggestion breaks, when its
 * rule has one. [planDiff] lists each workout
 * a plan revision changes and [notes] what else the card says, such as its goal line (SPEC AC 62, 214).
 * [advisoryReason] says why an advisory card cannot be accepted when the rule's usual notice does not (an Away card on a
 * plan RunningCoach does not revise, SPEC AC 61, 75). [calendarWorkout] marks a suggestion about the athlete's calendar
 * workouts that are not part of a plan, whose target is a calendar event (DOMAIN "Calendar workouts"). [title] is the
 * card's own title, when it has one, and [weekEdits] the workouts a [SuggestionAction.TrimWeek] card changes.
 */
data class Suggestion(
    val ruleId: String,
    val reason: String,
    val citation: String,
    val targetWorkoutId: Long?,
    val targetDate: LocalDate?,
    val groupId: String?,
    val writable: Boolean,
    val before: WorkoutSnapshot?,
    val after: WorkoutSnapshot?,
    val currentValue: String?,
    val proposedValue: String?,
    val fingerprint: String,
    val action: SuggestionAction? = null,
    val threshold: ThresholdBasis? = null,
    val targetKind: WorkoutKind? = null,
    val afterVolume: Double? = null,
    val volumeUnit: VolumeUnit? = null,
    val change: ProposedChange? = null,
    val planDiff: List<PlanDiffLine> = emptyList(),
    val notes: List<String> = emptyList(),
    val advisoryReason: String? = null,
    val walksCounted: Boolean = false,
    val problem: String? = null,
    val calendarWorkout: Boolean = false,
    val title: String? = null,
    val weekEdits: List<WeekEdit> = emptyList(),
    /**
     * The workout and day the finding is about: its target's, or for an advisory with none its subject's, which
     * [targetWorkoutId] and [targetDate] leave out. A move or deletion of a calendar workout compares findings by them
     * (`LooseEdits.newFindings`).
     */
    val subjectWorkoutId: Long? = null,
    val subjectDate: LocalDate? = null,
    /** What a check that quotes this finding says of it, when its [reason] also describes its changes: rule 1's week card. */
    val findingText: String? = null,
) {
    /** Line diff of title plus workout text as shown ([WorkoutSnapshot.shown]), before against after; empty without both (AC 64). */
    fun diff(): List<DiffLine> {
        val from = before ?: return emptyList()
        val to = after ?: return emptyList()
        return diffLines(from.shown, to.shown)
    }
}
