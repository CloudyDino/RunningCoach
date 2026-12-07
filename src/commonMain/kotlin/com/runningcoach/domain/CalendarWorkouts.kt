package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * The athlete's run workouts on the calendar from this week's Monday, read as one ad-hoc schedule ([plan], dated from
 * the Monday of the first of them, each workout keeping its event's id): the [loose] ones, calendar workouts no plan placed, which the
 * calendar checks may edit, and every other one, such as the applied plan's, counted as load beside them and never
 * edited ([fixed]). [upcoming] is the loose workouts from today on, read or not; [unreadable] those of them whose steps
 * could not be read, which are left out rather than guessed at (DOMAIN "Calendar workouts"). The list's span runs from
 * its first loose workout from today, or that week's Monday when the Monday is today or later, in whole 7-day periods
 * through its last ([span]).
 */
data class CalendarSchedule(
    val plan: AnalysedPlan,
    val loose: Set<Long>,
    val upcoming: Int,
    val unreadable: List<CalendarEvent>,
    /** The week indexes of [plan] the list wholly covers with every run read, whose volume and share are judged. */
    val wholeWeeks: Set<Int> = emptySet(),
    /** The athlete's races (RACE_A/B/C events of a run type or none) by date from [plan]'s start: hard days, not load. */
    val races: Map<LocalDate, String> = emptyMap(),
) {
    /** The workouts of [plan] the checks read but never edit. */
    val fixed: Set<Long> get() = plan.workouts.map { it.workout.id }.toSet() - loose

    /**
     * The analysis input for this schedule (`RulesEngine.analyseCalendar`): the athlete's history and spans as [history],
     * the plan analysis's input, read them; this schedule in the plan's place with no plan intent, record, goal or race,
     * held to [ceiling] at the runs per week of its busiest week, as an external plan is; its workouts but the loose ones
     * are load the rules never edit. Only its [wholeWeeks] are judged for volume and share, its over-long runs chain as
     * cut, beside the applied plan each plan week is held to [planLimits] (the plan's own rule 1 limits), and its
     * [races] are hard days.
     */
    fun analysisInput(
        history: AnalysisInput,
        ceiling: Double?,
        planLimits: Map<LocalDate, Double> = emptyMap(),
    ): AnalysisInput =
        history.copy(
            plan = plan,
            methodKnown = true,
            runsPerWeek = (0 until plan.weekCount).maxOfOrNull { plan.week(it).size }?.coerceAtLeast(1) ?: 1,
            volumeCeiling = ceiling,
            raceDate = null,
            completedWorkouts = emptyList(),
            fullyLabelled = true,
            planBasis = null,
            goalTimeSec = null,
            goalBeforeLayoff = null,
            planIntent = PlanIntent.NONE,
            revisable = Revisable.NOT_BUILT_HERE,
            realignInput = null,
            acceptedDeviations = emptyList(),
            fixedWorkoutIds = fixed,
            judgedWeeks = wholeWeeks,
            planWeekLimits = planLimits,
            chainsPerRun = true,
            raceDays = races,
        )
}

/** Reads the athlete's calendar workouts that are not part of a plan (DOMAIN "Calendar workouts"). */
object CalendarWorkouts {
    /** The id of the folder a [CalendarSchedule] is dated in: no intervals.icu folder has it. */
    const val FOLDER_ID = -1L

    private const val FOLDER_NAME = "Calendar workouts"

    /**
     * Whether [event] is a loose calendar workout: a WORKOUT event of a run type ([RUN_TYPES]) with no plan link, that
     * no plan record maps to a moved workout of its plan ([planned]).
     */
    fun isLoose(
        event: CalendarEvent,
        planned: Set<Long>,
    ): Boolean = isRun(event) && event.planFolderId == null && event.planWorkoutId == null && event.id !in planned

    /** Whether [doc] can be read: it has steps, each with a duration or a distance. */
    fun isReadable(doc: WorkoutDoc?): Boolean {
        val leaves = doc?.leaves().orEmpty()
        return leaves.isNotEmpty() && leaves.all { it.durationSec != null || it.distanceM != null }
    }

    /**
     * The [CalendarSchedule] of [events], from the Monday on or before [today] to [last] and dated from the week of the
     * first run among them, classified under [method] at
     * [bands] (the athlete's current fitness, null without one) in [unit]; null when no loose workout is dated from
     * [today] to [last]. [planned] are the events a plan record maps to its moved workouts. A loose workout named or
     * labelled a race, or dated on one of the athlete's race events' days, is that race: counted as races are, and never
     * edited.
     */
    fun schedule(
        events: List<CalendarEvent>,
        today: LocalDate,
        last: LocalDate,
        planned: Set<Long>,
        method: TrainingMethod,
        bands: MethodBands?,
        unit: DistanceUnit,
    ): CalendarSchedule? {
        val runs = events.filter { isRun(it) && it.date in mondayOnOrBefore(today)..last }
        val loose = runs.filter { isLoose(it, planned) }
        val upcoming = loose.filter { it.date >= today }
        if (upcoming.isEmpty()) return null
        // From the week of the first run, so a week with none before it never stands as the level rule 1 rises from.
        val start = mondayOnOrBefore(runs.minOf { it.date })
        val workouts =
            runs
                .filter { isReadable(it.doc) }
                .sortedWith(compareBy({ it.date }, { it.id }))
                .map { PlanWorkout(it.id, FOLDER_ID, daysBetweenLong(start, it.date).toInt(), it.name, it.description, it.doc) }
        val races =
            events
                .filter { it.category in RACE_CATEGORIES && (it.type == null || it.type in RUN_TYPES) && it.date in start..last }
                .associate { it.date to it.name }
        // A run on a race day is the race (RR-2): counted as races are, and never edited.
        val plan =
            WorkoutClassifier.classifyCalendar(FolderSnapshot(FOLDER_ID, FOLDER_NAME, start), workouts, method, bands, unit, races.keys)
        val looseIds = loose.map { it.id }.toSet()
        val editable =
            plan.workouts
                .filter { it.workout.id in looseIds && it.kind != WorkoutKind.RACE }
                .map { it.workout.id }
                .toSet()
        val span = span(upcoming.minOf { it.date }, upcoming.maxOf { it.date }, today)
        val unreadWeeks = runs.filterNot { isReadable(it.doc) }.map { weekIndexFrom(start, it.date) }.toSet()
        val whole =
            (0..weekIndexFrom(start, last))
                .filter { i ->
                    val monday = start.plus(i, DateTimeUnit.WEEK)
                    monday >= span.first && monday.plus(DAYS_PER_WEEK - 1, DateTimeUnit.DAY) <= span.last && i !in unreadWeeks
                }.toSet()
        return CalendarSchedule(plan, editable, upcoming.size, upcoming.filterNot { isReadable(it.doc) }, whole, races)
    }

    /**
     * The days a list of workouts from [first] to [last] covers, read from today [today]: from [first], or its week's
     * Monday when that is today or later (the list opens its week with rest), through as many whole 7-day periods as
     * reach [last]. A weekly list (Monday to Sunday, or with its weekend free) covers its weeks, and one written for "the
     * next 7 days" from a Thursday covers no whole calendar week, so neither of its partial weeks is judged as whole.
     */
    fun span(
        first: LocalDate,
        last: LocalDate,
        today: LocalDate,
    ): DateStretch {
        val start = mondayOnOrBefore(first).takeIf { it >= today } ?: first
        val periods = daysBetweenLong(start, last) / DAYS_PER_WEEK + 1
        return DateStretch(start, start.plus((periods * DAYS_PER_WEEK - 1).toInt(), DateTimeUnit.DAY))
    }

    private val RACE_CATEGORIES = setOf(CalendarEvent.RACE_A, CalendarEvent.RACE_B, CalendarEvent.RACE_C)

    private fun isRun(event: CalendarEvent): Boolean = event.category == CalendarEvent.WORKOUT && event.type in RUN_TYPES
}
