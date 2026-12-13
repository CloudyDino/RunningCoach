package com.runningcoach.domain

/**
 * A validated request: [startDate] is the athlete's first day, [weeks] counts from [folderStart] through race week, or
 * through the last full week of a plan without a race; [anchorVdot] sets every band. The goal time, the down-week
 * interval, the availability and the limited weekdays are [PlanRequest]'s. [currentVolume] is the one the plan builds
 * from, a Post-race plan's V_race; [basis] holds it with the athlete volumes the progression builds from, which the
 * plan's record stores for rule 1 (SPEC AC 147).
 */
data class PlanSpec(
    val name: String,
    val method: TrainingMethod,
    val startDate: kotlinx.datetime.LocalDate,
    val goal: PlanGoal,
    val weeks: Int,
    val runsPerWeek: Int,
    val unavailableDays: Set<kotlinx.datetime.DayOfWeek>,
    val longRunDay: kotlinx.datetime.DayOfWeek,
    val volumeCeiling: Double,
    val anchorVdot: Double,
    val currentVolume: Double,
    val basis: ProgressionBasis,
    val goalTimeSec: Int? = null,
    val downWeekEvery: Int? = null,
    val availability: PlanAvailability = PlanAvailability.NONE,
    val limitedWeekdays: Map<kotlinx.datetime.DayOfWeek, Int?> = emptyMap(),
    /** The weekly volume a load-following taper is sized from instead of the plan's peak (0: the shortest taper); null for the peak. */
    val taperLoad: Double? = null,
    /** The day the request was validated ([PlanRequest.today]), which the plan's intent keeps as [PlanIntent.builtOn]. */
    val builtOn: kotlinx.datetime.LocalDate? = null,
    /** Whether [anchorVdot] is estimated from the athlete's easy runs ([AnchorSource.EASY_RUNS]), not a real effort (QA-1). */
    val anchorEstimated: Boolean = false,
    /** Whether [anchorVdot] is projected from planned training rather than measured from an effort. */
    val anchorProjected: Boolean = false,
    /** The selected anchor whose VDOT supplied the plan's paces; null only for plans built without an anchor. */
    val anchor: AnchorCandidate? = null,
    /**
     * The unit the plan's titles, distance steps and paces are written in, the athlete's display unit when it was built
     * (QA-6); a distance plan's runs are sized in tenths of it ([ProgressionRule.roundingUnit]).
     */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /**
     * Weeks each build level is held ([ProgressionRule.levels]): [ProgressionRule.BUILD_HOLD_WEEKS], or, for a Daniels
     * race plan whose 4-week holds fall short of the race's needs, [ProgressionRule.SHORT_BUILD_HOLD_WEEKS]
     * ([PlanRequestValidator]), a level above the past year's biggest week still held 4.
     */
    val buildHoldWeeks: Int = ProgressionRule.BUILD_HOLD_WEEKS,
) {
    /** The goal race's day, null for a plan without a race. */
    val raceDate: kotlinx.datetime.LocalDate? get() = (goal as? PlanGoal.Race)?.date

    /** The Monday on or before [startDate]: intervals.icu dates every plan workout from it (SPEC AC 129). */
    val folderStart: kotlinx.datetime.LocalDate get() = mondayOnOrBefore(startDate)

    /** 1 when [startDate] is not a Monday, so week 0 is a partial lead-in before full week 1, else 0 (SPEC AC 144). */
    val leadInWeeks: Int get() = leadInWeeks(folderStart, startDate)

    /** Full weeks F, race week included. */
    val fullWeeks: Int get() = weeks - leadInWeeks

    /**
     * The race plan's taper, as its method gives it for the race distance and the peak it tapers from
     * ([TrainingMethod.taperShape]) and the race's weekday ([TaperShape.forRaceOn]); null for a plan without a race. A
     * taper that follows the load ([TrainingMethod.taperFollowsLoad]) is sized from the peak week of this plan built with
     * the shortest taper, race week alone, once: a longer taper takes a build week, so its own peak is a little lower.
     */
    val taper: TaperShape? by lazy {
        (goal as? PlanGoal.Race)?.let { race ->
            val shape = method.taperShape(race.distanceM, taperBasis)
            shape.forRaceOn(race.date.dayOfWeek, HardDays.longRunWindow(method, shape.raceWeek))
        }
    }

    /** The weekly volume [taper] is sized from: [taperLoad] when set, else as [taper] says. */
    private val taperBasis: Double by lazy {
        val race = goal as? PlanGoal.Race
        when {
            taperLoad != null -> taperLoad
            race != null && method.taperFollowsLoad(race.distanceM) -> PlanGenerator.peakVolume(copy(taperLoad = 0.0))
            else -> currentVolume
        }
    }

    /** This spec with its [taper] kept whatever else a copy of it changes, as its ceiling: the plan it builds keeps its shape. */
    fun withTaperKept(): PlanSpec =
        if (taperLoad == null && (goal as? PlanGoal.Race)?.let { method.taperFollowsLoad(it.distanceM) } == true) {
            copy(taperLoad = taperBasis)
        } else {
            this
        }

    /** Build weeks B ([PlanType.buildWeeks]). */
    val buildWeeks: Int get() = goal.type.buildWeeks(fullWeeks, taper?.weeks ?: 0)

    /**
     * The plan's last day: race day, a Post-race plan's last recovery day (AC 128), or the Sunday of the last full week of
     * any other plan without a race.
     */
    val endDate: kotlinx.datetime.LocalDate get() = goal.lastDay(startDate)

    /** The week index, in weeks from [folderStart], of full week [fullWeek] (week 1 is the first). */
    fun weekIndex(fullWeek: Int): Int = leadInWeeks + fullWeek - 1

    /** The full-week number of the week [index] weeks from [folderStart]; null for the partial lead-in week. */
    fun fullWeekOf(index: Int): Int? = (index + 1 - leadInWeeks).takeIf { it >= 1 }

    /** The week index of the peak, full week B. */
    val peakWeekIndex: Int get() = weekIndex(buildWeeks)
}
