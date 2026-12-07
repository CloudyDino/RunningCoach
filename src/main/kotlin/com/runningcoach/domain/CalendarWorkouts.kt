package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The athlete's run workouts on the calendar from this week's Monday, read as one ad-hoc schedule ([plan], dated from
 * the Monday of the first of them, each workout keeping its event's id): the [loose] ones, calendar workouts no plan placed, which the
 * calendar checks may edit, and every other one, such as the applied plan's, counted as load beside them and never
 * edited ([fixed]). [upcoming] is the loose workouts from today on, read or not; [unreadable] those of them whose steps
 * could not be read, which are left out rather than guessed at (DOMAIN "Calendar workouts").
 */
data class CalendarSchedule(
    val plan: AnalysedPlan,
    val loose: Set<Long>,
    val upcoming: Int,
    val unreadable: List<CalendarEvent>,
) {
    /** The workouts of [plan] the checks read but never edit. */
    val fixed: Set<Long> get() = plan.workouts.map { it.workout.id }.toSet() - loose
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
     * labelled a race is counted, as a race is, and never edited.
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
                .map { PlanWorkout(it.id, FOLDER_ID, ChronoUnit.DAYS.between(start, it.date).toInt(), it.name, it.description, it.doc) }
        val plan = WorkoutClassifier.classifyCalendar(FolderSnapshot(FOLDER_ID, FOLDER_NAME, start), workouts, method, bands, unit)
        val looseIds = loose.map { it.id }.toSet()
        val editable = workouts.filter { it.id in looseIds && !WorkoutClassifier.isLabelledRace(it) }.map { it.id }.toSet()
        return CalendarSchedule(plan, editable, upcoming.size, upcoming.filterNot { isReadable(it.doc) })
    }

    private fun isRun(event: CalendarEvent): Boolean = event.category == CalendarEvent.WORKOUT && event.type in RUN_TYPES
}
