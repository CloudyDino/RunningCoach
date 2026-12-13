package com.runningcoach.domain

import kotlinx.datetime.LocalDate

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
    /** Whether [anchor] is projected; used by direct realignment inputs that do not supply [realignAnchor]. */
    val anchorProjected: Boolean = false,
    val anchorName: String? = null,
    /** The fitness anchor to carry into Realign; threshold advice always uses [anchor] and [anchorVdot]. */
    val realignAnchor: AnchorCandidate? = null,
    val realignAnchorProjected: Boolean = false,
    /** The id of the athlete's first sport-settings record covering `Run`, the one the threshold card writes. */
    val thresholdSettingsId: Long? = null,
    /** The plan folder whose shared anchor a threshold action must still match, when one supplied the paces. */
    val thresholdAnchorFolderId: Long? = null,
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
    val fixedWorkoutIds: Set<Long> = emptySet(),
    val judgedWeeks: Set<Int>? = null,
    val planWeekLimits: Map<LocalDate, Double> = emptyMap(),
    val chainsPerRun: Boolean = false,
    val raceDays: Map<LocalDate, String> = emptyMap(),
) {
    fun judgesWeek(i: Int): Boolean = judgedWeeks?.contains(i) ?: true

    /**
     * The first day an Away or Realign card's plan changes: today, or tomorrow once [activities] hold today's run
     * ([PlanRevision.firstChangeableDay], REQUEST 14).
     */
    val firstChangeableDay: LocalDate get() = PlanRevision.firstChangeableDay(today, activities)
}
