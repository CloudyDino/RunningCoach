package com.runningcoach.domain

import java.time.LocalDate

/** Wellness `injury` at or above this, on intervals.icu's 1–4 scale, counts as a niggle worth reporting. */
const val INJURY_NIGGLE_THRESHOLD = 2.0

/**
 * An injury the athlete reported in the app, or a SICK or INJURED span of their calendar when [fromCalendar]; it stays
 * active until [resolvedOn] is set (AC 68).
 */
data class InjuryReport(
    val startDate: LocalDate,
    val note: String,
    val resolvedOn: LocalDate?,
    val fromCalendar: Boolean = false,
) {
    val active: Boolean get() = resolvedOn == null
}

/** A plan workout the athlete has completed on [date]. */
data class CompletedWorkout(
    val workoutId: Long,
    val date: LocalDate,
)

/**
 * One row of an Away card's plan diff (SPEC AC 62): the workout's date as [label], its title [now] and the title it
 * becomes, [proposed]; null when it is removed.
 */
data class PlanDiffLine(
    val label: String,
    val now: String,
    val proposed: String?,
)

/**
 * What accepting a suggestion does; a suggestion without one is advisory. Only a [WorkoutEdit] depends on the edit
 * encoding and the plan's labels to be writable (`RulesEngine`).
 */
sealed interface SuggestionAction {
    /** Writes the suggestion's after text to its target workout in intervals.icu (`AcceptService`). */
    data object WorkoutEdit : SuggestionAction

    /** Stores [update] in the analysed plan's record only; no request to intervals.icu (SPEC AC 85). */
    data class StoreGoal(
        val update: GoalUpdate,
    ) : SuggestionAction

    /**
     * After the user confirms, writes the threshold pace [tPaceSecPerMi] to the athlete's Run sport-settings record
     * [settingsId]. It rests on [anchor], the default anchor at the analysis, and on the setting [settingSecPerMi] then
     * read (null when unset); the write is refused when either no longer holds (SPEC AC 88, 89, 91).
     */
    data class WriteThreshold(
        val settingsId: Long,
        val tPaceSecPerMi: Double,
        val anchor: AnchorCandidate,
        val settingSecPerMi: Double?,
    ) : SuggestionAction

    /**
     * Revises the analysed plan around the away [stretch] it was not built around: its workouts from today, or from
     * tomorrow once today's run is done ([AnalysisInput.firstChangeableDay]), with [ops]
     * applied, and [goal], when set, as the moved goal (SPEC AC 61–68, 214). On a Race plan whose stretch's return window
     * runs into its peak or taper, the card carries the [laterRace] note, and [realignOffered] when the plan can be
     * realigned instead (an applied plan built here, AC 77, 133).
     */
    data class ReviseForAway(
        val stretch: DateStretch,
        val ops: List<RevisionOp>,
        val goal: GoalUpdate?,
        val laterRace: LaterRaceNote? = null,
        val realignOffered: Boolean = false,
    ) : SuggestionAction

    /** Writes [proposal]'s realigned plan in place of the analysed one (SPEC AC 133, 146), once it is acceptable. */
    data class Realign(
        val proposal: RealignProposal,
    ) : SuggestionAction
}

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
    val firstChangeableDay: LocalDate get() = PlanRevision.firstChangeableDay(today, activities)
}

/**
 * Whether an Away card's revision of the analysed plan can be written, else why not ([reason], which its advisory card
 * states): a revision is written only for the athlete's applied plan, built here (its record's origin GENERATED), whose
 * record names that athlete and the owner (SPEC AC 61, 75).
 */
enum class Revisable(
    val reason: String?,
) {
    YES(null),
    NOT_BUILT_HERE("the plan was not built in RunningCoach, so RunningCoach does not revise it"),
    NOT_APPLIED("this plan is not the athlete's applied plan, so RunningCoach does not revise it; analyse the applied plan"),
    OTHER_ATHLETE("this plan was built for another athlete, so RunningCoach does not revise it for this one"),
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
