package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * Everything one analysis reads. [plan] is null when no plan folder is analysed; [methodKnown] is false when the plan's
 * method was neither recorded nor chosen; [volumeCeiling] is the effective ceiling (`Analytics.effectiveCeiling`) in
 * the plan method's unit, as are [athleteBasis] and [planBasis]; [activities] cover [activitiesFrom] through [today];
 * [thresholdPaceSetting] is the athlete's Run threshold pace in sec/mi.
 */
data class AnalysisInput(
    val today: LocalDate,
    val plan: AnalysedPlan?,
    val methodKnown: Boolean,
    val runsPerWeek: Int,
    val volumeCeiling: Double?,
    val activities: List<RunActivity>,
    val activitiesFrom: LocalDate,
    val wellness: List<WellnessRecord>,
    val injuryReports: List<InjuryReport>,
    val anchorVdot: Double?,
    val thresholdPaceSetting: Double?,
    val raceDate: LocalDate?,
    val completedWorkouts: List<CompletedWorkout>,
    val rejectedFingerprints: Set<String>,
    /** False for a plan built outside the app (`WorkoutClassifier.isFullyLabelled`); every edit to it is then advisory. */
    val fullyLabelled: Boolean = true,
    /** SICK, INJURED and HOLIDAY spans overlapping [activitiesFrom] onwards, and the athlete's away periods. */
    val calendarSpans: List<CalendarSpan> = emptyList(),
    /** The athlete's progression basis as of [today] (`Analytics.volumeBasis`). */
    val athleteBasis: ProgressionBasis = ProgressionBasis(),
    /**
     * The basis a generated [plan] was built from, as its record stores it; null for an external plan or a record
     * written before bases were stored, which rule 1 judges by [athleteBasis] instead.
     */
    val planBasis: ProgressionBasis? = null,
    /** The analysed plan's goal time in seconds, as its record stores it; null when none is set. */
    val goalTimeSec: Int? = null,
    /** The goal before the layoff that last moved [goalTimeSec]; null when no layoff card was accepted since it was set. */
    val goalBeforeLayoff: GoalBeforeLayoff? = null,
    /** The current fitness anchor [anchorVdot] comes from, and its activity's name; null without one. */
    val anchor: AnchorCandidate? = null,
    val anchorName: String? = null,
    /** The id of the athlete's first sport-settings record covering `Run`, the one the threshold card writes. */
    val thresholdSettingsId: Long? = null,
    /**
     * What [plan] meant its weeks to be (SPEC AC 178–184); [PlanIntent.NONE] when unknown (an external plan, a legacy
     * record), a Race plan with nothing judged as intended.
     */
    val planIntent: PlanIntent = PlanIntent.NONE,
    /** Whether a revision of [plan] can be written, and if not why (SPEC AC 61, 75). */
    val revisable: Revisable = Revisable.NOT_BUILT_HERE,
    /** What [plan]'s record says it was built from, set only when it can be realigned (SPEC AC 133); else null. */
    val realignInput: RealignInput? = null,
    /** The deviations [plan]'s record stores as accepted for its moved workouts (move SPEC AC 110). */
    val acceptedDeviations: List<AcceptedDeviation> = emptyList(),
    /**
     * Whether rule 1 leaves out each down week of [planIntent] and the week after it, as it does for the generator's own
     * shape; false when it judges a user's move, which a down week does not excuse (QA-4).
     */
    val downWeeksExempt: Boolean = true,
) {
    /**
     * The first day an Away or Realign card's plan changes: today, or tomorrow once [activities] hold today's run
     * ([PlanRevision.firstChangeableDay], REQUEST 14).
     */
    val firstChangeableDay: LocalDate get() = PlanRevision.firstChangeableDay(today.toKotlinLocalDate(), activities).toJavaLocalDate()
}

/**
 * One coaching suggestion. A targeted suggestion names [targetWorkoutId] and shows [before]/[after]; an untargeted one
 * states [currentValue]/[proposedValue]. [action] is what accepting it does, null when there is nothing to accept, and
 * only a [writable] suggestion can be accepted (a workout edit that cannot be written is advisory). Suggestions sharing
 * a [groupId] come from one rule action spanning several workouts. [threshold] is what a threshold card rests on, shown
 * on the card. [targetKind] is the target's classified kind, null without a target. With a proposed workout,
 * [afterVolume] is its running outside repeat blocks, the figure its derived title leads with, in [volumeUnit], the
 * analysed plan method's, measured as the plan's own rules measure it, walks counted when [walksCounted] (COR-1); [change]
 * is the edit it makes. All three are null without one. [problem] is the specific limit the suggestion breaks, when its
 * rule has one. [planDiff] lists each workout
 * a plan revision changes and [notes] what else the card says, such as its goal line (SPEC AC 62, 214).
 * [advisoryReason] says why an advisory card cannot be accepted when the rule's usual notice does not (an Away card on a
 * plan RunningCoach does not revise, SPEC AC 61, 75).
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
) {
    /** Line diff of title plus workout text as shown ([WorkoutSnapshot.shown]), before against after; empty without both (AC 64). */
    fun diff(): List<DiffLine> {
        val from = before ?: return emptyList()
        val to = after ?: return emptyList()
        return diffLines(from.shown, to.shown)
    }
}
