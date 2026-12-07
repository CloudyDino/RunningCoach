package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.ceil

/**
 * What the user asked for; [startDate] null means the default start, [volumeCeiling] is in the method's unit.
 * [basis] holds the athlete volumes the progression builds from, in the method's unit too (SPEC AC 40, 43, 56, 150):
 * its current volume is the one typed when [ProgressionBasis.currentVolumeEdited], else the computed one.
 * [goalTimeSec] is the optional race goal, which only the plan's record keeps (SPEC AC 83). [downWeekEvery] is the down-week interval N, null for Off (AC 87).
 * [availability] is each plan date's resolved availability (SPEC AC 24); [limitedWeekdays] are the run pattern's LIMITED
 * weekdays, each with its cap in seconds or null for none (AC 58). The [goal] says what the plan builds toward, with
 * what its type needs (SPEC AC 110, 122–128).
 */
data class PlanRequest(
    val name: String,
    val method: TrainingMethod,
    val anchor: AnchorCandidate?,
    val goal: PlanGoalInput,
    val startDate: LocalDate?,
    val runsPerWeek: Int,
    val unavailableDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val volumeCeiling: Double?,
    val today: LocalDate,
    val basis: ProgressionBasis = ProgressionBasis(),
    val goalTimeSec: Int? = null,
    val downWeekEvery: Int? = null,
    val availability: PlanAvailability = PlanAvailability.NONE,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    /** The unit the plan is written in, the athlete's display unit (QA-6). */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
)

/** A rejected input; [field] is one of the `FIELD_` names on [PlanRequestValidator]. */
data class ValidationError(
    val field: String,
    val message: String,
)

sealed interface PlanValidation {
    data class Ok(
        val spec: PlanSpec,
    ) : PlanValidation

    data class Invalid(
        val errors: List<ValidationError>,
    ) : PlanValidation

    /** Generation cannot start until the user supplies what [message] asks for. */
    data class Blocked(
        val message: String,
    ) : PlanValidation
}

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
    val startDate: LocalDate,
    val goal: PlanGoal,
    val weeks: Int,
    val runsPerWeek: Int,
    val unavailableDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val volumeCeiling: Double,
    val anchorVdot: Double,
    val currentVolume: Double,
    val basis: ProgressionBasis,
    val goalTimeSec: Int? = null,
    val downWeekEvery: Int? = null,
    val availability: PlanAvailability = PlanAvailability.NONE,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    /** The weekly volume a load-following taper is sized from instead of the plan's peak (0: the shortest taper); null for the peak. */
    val taperLoad: Double? = null,
    /** The day the request was validated ([PlanRequest.today]), which the plan's intent keeps as [PlanIntent.builtOn]. */
    val builtOn: LocalDate? = null,
    /** Whether [anchorVdot] is estimated from the athlete's easy runs ([AnchorSource.EASY_RUNS]), not a real effort (QA-1). */
    val anchorEstimated: Boolean = false,
    /**
     * The unit the plan's titles, distance steps and paces are written in, the athlete's display unit when it was built
     * (QA-6); a distance plan's runs are sized in tenths of it ([ProgressionRule.roundingUnit]).
     */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
) {
    /** The goal race's day, null for a plan without a race. */
    val raceDate: LocalDate? get() = (goal as? PlanGoal.Race)?.date?.toJavaLocalDate()

    /** The Monday on or before [startDate]: intervals.icu dates every plan workout from it (SPEC AC 129). */
    val folderStart: LocalDate get() = mondayOnOrBefore(startDate)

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
    val endDate: LocalDate get() = goal.lastDay(startDate.toKotlinLocalDate()).toJavaLocalDate()

    /** The week index, in weeks from [folderStart], of full week [fullWeek] (week 1 is the first). */
    fun weekIndex(fullWeek: Int): Int = leadInWeeks + fullWeek - 1

    /** The full-week number of the week [index] weeks from [folderStart]; null for the partial lead-in week. */
    fun fullWeekOf(index: Int): Int? = (index + 1 - leadInWeeks).takeIf { it >= 1 }

    /** The week index of the peak, full week B. */
    val peakWeekIndex: Int get() = weekIndex(buildWeeks)
}

/**
 * The plan builder's non-blocking notice for a [ceiling] above the safe-ramp [peak] (SPEC AC 60): reaching it from
 * [currentVolume] in [buildWeeks] weeks exceeds the safe build rate. [recentInjury] names a recent injury as why regain
 * is off (AC 150); [longestWeek1Run], set when the per-run guard shortened a week-1 run, comes with the athlete's
 * [recentLongestRun] (AC 61). Volumes are in the method's unit; [message] shows them in the user's.
 */
data class SafeBuildWarning(
    val ceiling: Double,
    val currentVolume: Double,
    val buildWeeks: Int,
    val peak: Double,
    val recentInjury: Boolean,
    val longestWeek1Run: Double?,
    val recentLongestRun: Double?,
    val builtPeak: Double? = null,
) {
    /**
     * The notice, each volume shown by [volume]; the peak it names is the plan's own peak week, [builtPeak], when known,
     * so it reads as the preview's Peak week and the new-territory notice do (QA-26), else the safe-ramp [peak].
     */
    fun message(volume: (Double) -> String): String {
        val injury = if (recentInjury) " A recent injury rules out a faster regain of your past volume." else ""
        val perRun =
            longestWeek1Run
                ?.let { longest ->
                    val recent = recentLongestRun?.let { "your longest recent run is ${volume(it)}" }
                    " Your longest week-1 run is ${volume(longest)}; ${recent ?: "you have no recent run"}."
                }.orEmpty()
        return "Reaching ${volume(ceiling)} from ${volume(currentVolume)} in $buildWeeks weeks exceeds the safe build rate; " +
            "the plan will peak at ${volume(builtPeak ?: peak)}." + injury + perRun
    }
}

object PlanRequestValidator {
    const val FIELD_RUNS_PER_WEEK = "runsPerWeek"
    const val FIELD_RACE_DATE = "raceDate"
    const val FIELD_START_DATE = "startDate"
    const val FIELD_LONG_RUN_DAY = "longRunDay"
    const val FIELD_RACE_DISTANCE = "raceDistanceM"
    const val FIELD_VOLUME_CEILING = "volumeCeiling"
    const val FIELD_ANCHOR = "anchor"
    const val FIELD_DOWN_WEEKS = "downWeeks"
    const val FIELD_WEEKS = "weeks"
    const val FIELD_RACE_DAY = "raceDay"

    /** The race-date and race-day errors while each is still to be chosen; the form reports them before validating. */
    const val RACE_DATE_MISSING = "Choose a race date."
    const val RACE_DAY_MISSING = "Choose a race day."

    /** A Post-race plan's start-date error once its recovery has ended (SPEC AC 110). */
    const val RECOVERY_OVER_MESSAGE = "Recovery from this race is over"

    const val NO_ANCHOR_MESSAGE =
        "Mark an activity as a hard effort or enter a recent race result, so the plan has a fitness anchor."
    const val NO_CEILING_MESSAGE = "Enter a weekly volume ceiling, so the plan knows how much volume it may build to."
    const val NO_CURRENT_VOLUME_MESSAGE = "Enter your current weekly volume, so the plan has a starting volume."
    const val NO_FITTING_CEILING_MESSAGE = "No weekly volume ceiling fits this plan."

    /** The runs per week a plan may have (SPEC "Generator input limits and constraints"). */
    val RUNS_PER_WEEK = 3..7

    /** The weeks a plan may run, as [planWeeks] counts them (SPEC "Generator input limits and constraints"). */
    val PLAN_WEEKS = com.runningcoach.domain.PLAN_WEEKS

    /** The full weeks a Base plan may run (SPEC AC 110), and its default (app default, no book source). */
    val BASE_WEEKS = 6..30
    const val DEFAULT_BASE_WEEKS = com.runningcoach.domain.DEFAULT_BASE_WEEKS

    /** The weeks field's error for a number outside [BASE_WEEKS]. */
    val BASE_WEEKS_MESSAGE = "Choose ${BASE_WEEKS.first} to ${BASE_WEEKS.last} weeks."

    /** A Maintenance plan's blocks and their weeks (SPEC AC 107, 118). */
    const val MAINTENANCE_BLOCKS = com.runningcoach.domain.MAINTENANCE_BLOCKS
    const val MAINTENANCE_BLOCK_WEEKS = com.runningcoach.domain.MAINTENANCE_BLOCK_WEEKS

    /** The full weeks of a Maintenance plan: [MAINTENANCE_BLOCKS] blocks of [MAINTENANCE_BLOCK_WEEKS] (SPEC AC 118). */
    const val MAINTENANCE_WEEKS = MAINTENANCE_BLOCKS * MAINTENANCE_BLOCK_WEEKS

    /** The most weeks any plan runs, [planWeeks] counting a Base plan's lead-in week. */
    val LONGEST_PLAN_WEEKS = maxOf(PLAN_WEEKS.last, BASE_WEEKS.last + 1)

    /** The down-week intervals a plan may have; null is Off (SPEC AC 86). */
    val DOWN_WEEK_INTERVALS = setOf(3, 4, 5)

    /**
     * The down week's place in its cycle for the interval [every]: N build weeks then the down week, so N = 3 is the
     * "4th" week, as the Down weeks select and its error name it.
     */
    fun downWeekOrdinal(every: Int): String {
        val n = every + 1
        val suffix =
            when {
                n % ORDINAL_HUNDRED in ORDINAL_TEENS -> "th"
                n % ORDINAL_TEN == 1 -> "st"
                n % ORDINAL_TEN == 2 -> "nd"
                n % ORDINAL_TEN == 3 -> "rd"
                else -> "th"
            }
        return "$n$suffix"
    }

    private const val ORDINAL_TEN = 10
    private const val ORDINAL_HUNDRED = 100
    private val ORDINAL_TEENS = 11..13

    /** The down-week field's error, naming every one of [DOWN_WEEK_INTERVALS]: "every 4th, 5th or 6th week, or Off". */
    val DOWN_WEEKS_MESSAGE =
        DOWN_WEEK_INTERVALS.sorted().map(::downWeekOrdinal).let {
            "Choose down weeks every ${it.dropLast(1).joinToString(", ")} or ${it.last()} week, or Off."
        }

    // The standard race distances anchors normalise to (SPEC AC 45), a mile through a marathon.
    private val RACE_DISTANCE_M = METERS_PER_MILE..MARATHON_M
    private const val TENTHS = 10.0

    /** The first Monday strictly after [today], so a Monday's default is the next week. */
    fun defaultStartDate(today: LocalDate): LocalDate = defaultPlanStart(today.toKotlinLocalDate()).toJavaLocalDate()

    /** Weeks from the Monday on or before [start] through the race week, inclusive; past [Int]'s range, its bound. */
    fun planWeeks(
        start: LocalDate,
        raceDate: LocalDate,
    ): Int = com.runningcoach.domain.planWeeks(start.toKotlinLocalDate(), raceDate.toKotlinLocalDate())

    /** [planWeeks] counted whole, so a race date however far off never wraps into the plan range (SPEC AC 139). */
    fun weeksBetween(
        start: LocalDate,
        raceDate: LocalDate,
    ): Long = planWeeksBetween(start.toKotlinLocalDate(), raceDate.toKotlinLocalDate())

    /** Why a race on [raceDate], [weeks] plan weeks away, is out of [PLAN_WEEKS]. */
    fun planWeeksMessage(
        raceDate: LocalDate?,
        weeks: Long?,
    ): String =
        "The race date ${raceDate?.let(::formatDisplayDate)} makes a $weeks-week plan; plans run ${PLAN_WEEKS.first} to " +
            "${PLAN_WEEKS.last} weeks."

    /**
     * Full weeks F from [start] to [raceDate], race week included: [planWeeks] less the partial lead-in a start after
     * its Monday opens with (SPEC AC 144, 159, 160, 168).
     */
    fun fullWeeks(
        start: LocalDate,
        raceDate: LocalDate,
    ): Int = planWeeks(start, raceDate) - leadInWeeks(mondayOnOrBefore(start), start)

    /**
     * A missing anchor or current volume blocks; then every invalid field is reported at once; then a missing ceiling
     * blocks, and so does a plan no ceiling fits. Whether the ceiling fits the plan is checked only once every other
     * field is valid, because the plan must be built to know.
     */
    fun validate(req: PlanRequest): PlanValidation {
        val unbounded =
            when (val checked = check(req)) {
                is PlanValidation.Ok -> checked.spec
                else -> return checked
            }
        val ceiling =
            when (req.goal.type) {
                // A Post-race plan has no ceiling field: its volume is set by V_race (SPEC AC 108, 124).
                PlanType.POST_RACE -> unbounded.currentVolume
                PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE ->
                    req.volumeCeiling?.takeIf { it > 0.0 } ?: return PlanValidation.Blocked(NO_CEILING_MESSAGE)
            }
        val spec = unbounded.copy(volumeCeiling = ceiling)
        // No time away or dated limited day makes a plan Invalid or Blocked (SPEC AC 48), so the fit is judged without
        // them; the run pattern's limited weekdays shape every week, as its run days do, so it is judged with them (AC 233).
        val unheld = spec.copy(availability = PlanAvailability.NONE)
        if (PlanGenerator.fitsAt(unheld, ceiling)) return PlanValidation.Ok(spec)
        // Too low a ceiling leaves runs under the method minimum or no room to taper (a marathon on a low ceiling).
        val minimum = minimumCeiling(unheld) ?: return PlanValidation.Blocked(NO_FITTING_CEILING_MESSAGE)
        val message = ceilingMessage(ceiling, minimum, req.runsPerWeek, req.method.volumeUnit, req.distanceUnit)
        return PlanValidation.Invalid(listOf(ValidationError(FIELD_VOLUME_CEILING, message)))
    }

    /**
     * Why a [ceiling] the plan does not fit is rejected, naming the [minimum] ceiling it fits at. A ceiling at or above
     * the minimum gets its own wording; no known input reaches it, as sessions and easy runs drop before a week fails,
     * so a plan fits at every grid value from its minimum to its safe-ramp peak. A distance is in [distanceUnit].
     */
    internal fun ceilingMessage(
        ceiling: Double,
        minimum: Double,
        runsPerWeek: Int,
        unit: VolumeUnit,
        distanceUnit: DistanceUnit = DistanceUnit.MI,
    ): String {
        val forPlan = "for $runsPerWeek runs a week and this race"
        return if (minimum > ceiling) {
            "The weekly volume ceiling must be at least ${volumeText(minimum, unit, distanceUnit)} $forPlan."
        } else {
            "This plan does not fit a weekly volume ceiling of ${volumeText(ceiling, unit, distanceUnit)} $forPlan; it fits at " +
                "${volumeText(minimum, unit, distanceUnit)}."
        }
    }

    /**
     * The ceiling a blank ceiling field stands for: the safe-ramp peak of [req]'s plan, whatever [req]'s own ceiling
     * (SPEC AC 59), held to the new-territory cap ([NewTerritory.defaultCeiling]). Null while [req] lacks an anchor or
     * a current volume or has an invalid field, so its plan cannot be built.
     */
    fun defaultCeiling(req: PlanRequest): Double? =
        (check(req.copy(volumeCeiling = null)) as? PlanValidation.Ok)?.spec?.let {
            NewTerritory.defaultCeiling(it, PlanGenerator.safeRampPeak(it))
        }

    /**
     * The notice for a [plan] whose ceiling is above [peak], its spec's safe-ramp peak (`PlanGenerator.safeRampPeak`) (SPEC
     * AC 60, 61, 150). Null for a ceiling at or below the peak, or within [ProgressionRule.roundingTolerance] of it,
     * where the plan peaks at the ceiling as far as the generator's rounding can tell (AC 62), and for a plan that builds
     * to no ceiling ([PlanType.buildsToCeiling]): a Maintenance plan holds at the current volume whatever its ceiling.
     */
    fun safeBuildWarning(
        plan: GeneratedPlan,
        peak: Double,
    ): SafeBuildWarning? {
        val spec = plan.spec
        if (!spec.goal.type.buildsToCeiling) return null
        if (spec.volumeCeiling <= peak + ProgressionRule.roundingTolerance(spec.method.volumeUnit)) return null
        return SafeBuildWarning(
            ceiling = spec.volumeCeiling,
            currentVolume = spec.currentVolume,
            buildWeeks = spec.buildWeeks,
            peak = peak,
            recentInjury = spec.basis.recentInjury,
            longestWeek1Run = plan.longestWeek1Run,
            recentLongestRun = spec.basis.recentLongestRun,
            builtPeak = plan.weeks.maxOfOrNull { it.volume },
        )
    }

    /**
     * [req] as a spec with no ceiling yet ([PlanGenerator.LARGEST_CEILING]), or why it has none: a missing anchor or
     * current volume, or every invalid field, a too-large ceiling among them. Whether the plan fits the ceiling is left
     * to the caller.
     */
    private fun check(req: PlanRequest): PlanValidation {
        val anchor = req.anchor ?: return PlanValidation.Blocked(NO_ANCHOR_MESSAGE)
        val vRace = (req.goal as? PlanGoalInput.PostRace)?.vRace
        val currentVolume =
            when (req.goal.type) {
                // A Post-race plan's V_race is the current volume as of race day, else one the user typed (SPEC AC 127).
                PlanType.POST_RACE -> vRace ?: req.basis.currentVolume?.takeIf { req.basis.currentVolumeEdited }
                PlanType.RACE, PlanType.BASE, PlanType.MAINTENANCE -> req.basis.currentVolume
            } ?: return PlanValidation.Blocked(NO_CURRENT_VOLUME_MESSAGE)
        val start = req.startDate ?: defaultStartDate(req.today)
        val availableDays = DayOfWeek.entries.size - req.unavailableDays.size
        val race = req.goal as? PlanGoalInput.Race
        // Maintenance and Post-race plans have no down weeks, so they ignore the setting (SPEC AC 118, 126).
        val downWeeks = req.goal.type.hasDownWeeks
        // Null while a race date or race day is still to be chosen.
        val goal = req.goal.goal()
        val weeks = goal?.weeks(start.toKotlinLocalDate())
        val anchorVdot = AnchorSelector.anchorVdot(anchor)
        val errors =
            buildList {
                if (req.runsPerWeek !in RUNS_PER_WEEK) {
                    add(
                        ValidationError(
                            FIELD_RUNS_PER_WEEK,
                            "Runs per week must be ${RUNS_PER_WEEK.first} to ${RUNS_PER_WEEK.last}, not ${req.runsPerWeek}.",
                        ),
                    )
                } else if (req.runsPerWeek > availableDays) {
                    add(
                        ValidationError(
                            FIELD_RUNS_PER_WEEK,
                            "Runs per week (${req.runsPerWeek}) exceeds the $availableDays weekdays not marked unavailable.",
                        ),
                    )
                }
                if (start.isBefore(req.today)) {
                    add(
                        ValidationError(
                            FIELD_START_DATE,
                            "The start date ${formatDisplayDate(start)} is before today (${formatDisplayDate(req.today)}).",
                        ),
                    )
                }
                if (race != null && weeks == null) {
                    add(ValidationError(FIELD_RACE_DATE, RACE_DATE_MISSING))
                } else if (race != null && weeks !in PLAN_WEEKS) {
                    add(ValidationError(FIELD_RACE_DATE, planWeeksMessage(race.date?.toJavaLocalDate(), weeks?.toLong())))
                }
                when (val input = req.goal) {
                    is PlanGoalInput.Base ->
                        if (input.weeks !in BASE_WEEKS) {
                            add(ValidationError(FIELD_WEEKS, BASE_WEEKS_MESSAGE))
                        }
                    is PlanGoalInput.PostRace ->
                        when {
                            input.race == null -> add(ValidationError(FIELD_RACE_DAY, RACE_DAY_MISSING))
                            input.race.raceDate.toJavaLocalDate() > start ->
                                add(ValidationError(FIELD_RACE_DAY, "The race day is after the start date."))
                            start > input.race.lastRecoveryDay.toJavaLocalDate() ->
                                add(
                                    ValidationError(FIELD_START_DATE, RECOVERY_OVER_MESSAGE),
                                )
                        }
                    is PlanGoalInput.Race, PlanGoalInput.Maintenance -> Unit
                }
                // A plan without a race needs no race distance (SPEC AC 110).
                if (race != null && (!race.distanceM.isFinite() || race.distanceM !in RACE_DISTANCE_M)) {
                    add(
                        ValidationError(
                            FIELD_RACE_DISTANCE,
                            "The race distance must be ${formatDecimal(RACE_DISTANCE_M.start)} m to " +
                                "${formatDecimal(RACE_DISTANCE_M.endInclusive)} m, not ${race.distanceM} m.",
                        ),
                    )
                } else if (race != null && Vdot.raceTimeSecOrNull(anchorVdot, race.distanceM) == null) {
                    add(ValidationError(FIELD_RACE_DISTANCE, "The fitness anchor predicts no race time over ${race.distanceM} m."))
                } else if (req.method.bandRaceDistancesM.any { Vdot.raceTimeSecOrNull(anchorVdot, it) == null }) {
                    // Generation would throw on the first band whose race distance the anchor cannot pace.
                    add(
                        ValidationError(
                            FIELD_ANCHOR,
                            "The fitness anchor (VDOT ${formatOneDecimal(anchorVdot)}) is outside the range this method can pace.",
                        ),
                    )
                }
                if ((req.volumeCeiling ?: 0.0) > PlanGenerator.LARGEST_CEILING) {
                    add(ValidationError(FIELD_VOLUME_CEILING, "The weekly volume ceiling is too large to build a plan for."))
                }
                if (downWeeks && req.downWeekEvery != null && req.downWeekEvery !in DOWN_WEEK_INTERVALS) {
                    add(ValidationError(FIELD_DOWN_WEEKS, DOWN_WEEKS_MESSAGE))
                }
                if (req.longRunDay in req.unavailableDays) {
                    add(
                        ValidationError(
                            FIELD_LONG_RUN_DAY,
                            "The long-run day, ${req.longRunDay.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}, is marked unavailable.",
                        ),
                    )
                }
            }
        if (errors.isNotEmpty()) return PlanValidation.Invalid(errors)
        // A goal without its race date or race day is an error above, so the goal and its weeks are set.
        return PlanValidation.Ok(
            PlanSpec(
                name = req.name,
                method = req.method,
                startDate = start,
                goal = checkNotNull(goal),
                weeks = checkNotNull(weeks),
                runsPerWeek = req.runsPerWeek,
                unavailableDays = req.unavailableDays,
                longRunDay = req.longRunDay,
                volumeCeiling = PlanGenerator.LARGEST_CEILING,
                anchorVdot = anchorVdot,
                currentVolume = currentVolume,
                basis = req.basis.copy(currentVolume = currentVolume, currentVolumeEdited = req.basis.currentVolumeEdited && vRace == null),
                goalTimeSec = req.goalTimeSec,
                downWeekEvery = req.downWeekEvery.takeIf { downWeeks },
                availability = req.availability,
                limitedWeekdays = req.limitedWeekdays,
                builtOn = req.today,
                anchorEstimated = anchor.source == AnchorSource.EASY_RUNS,
                distanceUnit = req.distanceUnit,
            ),
        )
    }

    /**
     * The smallest ceiling on the [ProgressionRule.volumeStep] grid, from the generator's [PlanGenerator.ceilingFloor]
     * up to the safe-ramp peak, at which [spec]'s plan fits; the peak itself when no grid value below it fits (SPEC
     * AC 12). Null, without scanning, when the plan does not fit even at the safe-ramp peak (AC 13).
     */
    internal fun minimumCeiling(spec: PlanSpec): Double? {
        val peak = PlanGenerator.safeRampPeak(spec)
        if (!PlanGenerator.fitsAt(spec, peak)) return null
        val step = ProgressionRule.volumeStep(spec.method.volumeUnit)
        // Grid values under the floor cannot fit; starting a step at or below it skips none that can.
        val first = (PlanGenerator.ceilingFloor(spec) / step).toInt().coerceAtLeast(1)
        return generateSequence(first) { it + 1 }
            .map { it * step }
            .takeWhile { it < peak }
            .firstOrNull { PlanGenerator.fitsAt(spec, it) } ?: peak
    }

    /** [volume] rounded up to the unit the user enters it in, so entering the text clears the check. */
    private fun volumeText(
        volume: Double,
        unit: VolumeUnit,
        distanceUnit: DistanceUnit,
    ): String =
        when (unit) {
            VolumeUnit.DISTANCE_M -> "${formatOneDecimal(ceil(volume / distanceUnit.metres * TENTHS) / TENTHS)} ${distanceUnit.label}"
            VolumeUnit.TIME_SEC -> "${ceil(volume / SECONDS_PER_MINUTE).toInt()} min"
        }
}
