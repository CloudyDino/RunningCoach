package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.EventState
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.leaves
import com.runningcoach.domain.volumeOf
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

/**
 * What one calendar chip shows: a planned workout and its outcome, a run with no planned workout, or a calendar event
 * that is not a workout (a note, race marker, holiday or sickness). Only [planned] states count as planned runs.
 */
enum class EntryState(
    val planned: Boolean,
) {
    PLANNED(true),
    COMPLETED(true),
    MISSED(true),
    UNPLANNED(false),
    NOTE(false),
}

/**
 * One chip on the month grid. [zone] is the workout's main training zone, null when the workout is unknown;
 * [plannedDistanceM] / [plannedTimeSec] are the workout's volume as the domain estimates it, each present only when
 * the workout states that kind of volume; [activity] is the run that completed it.
 */
data class DayEntry(
    val date: LocalDate,
    val title: String,
    val state: EntryState,
    val zone: Zone?,
    val race: Boolean,
    val plannedDistanceM: Double?,
    val plannedTimeSec: Double?,
    val event: CalendarEvent?,
    val workout: PlanWorkout?,
    val activity: RunActivity?,
) {
    /** Whether [other] is the same workout or run, possibly rebuilt from newer reads. */
    fun sameAs(other: DayEntry): Boolean =
        if (event != null) other.event?.id == event.id else activity != null && other.event == null && other.activity?.id == activity.id
}

data class CalendarDay(
    val date: LocalDate,
    val inMonth: Boolean,
    val isToday: Boolean,
    val entries: List<DayEntry>,
)

/**
 * A Monday–Sunday row with its totals: planned, done and missed count planned workouts only; [doneDistanceM] counts
 * every run on the row's days, planned or not.
 */
data class CalendarWeek(
    val monday: LocalDate,
    val days: List<CalendarDay>,
    val plannedDistanceM: Double,
    val doneDistanceM: Double,
    val planned: Int,
    val done: Int,
    val missed: Int,
)

/** Lays a month's planned workouts and runs out as Monday-first week rows. */
object MonthGrid {
    /**
     * Days read past each edge of the grid: a workout may be run, and paired, a few days after its date, so its run can
     * fall in the next grid and its workout in the previous one.
     */
    const val PAIRING_MARGIN_DAYS = 7L

    /** The first Monday on or before [month]'s first day through the last Sunday on or after its last day. */
    fun span(month: YearMonth): Pair<LocalDate, LocalDate> =
        month.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) to
            month.atEndOfMonth().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))

    /**
     * The dates to read events and runs over for [month]'s grid: its [span] widened by [PAIRING_MARGIN_DAYS] each side.
     * Events are also read from [EventSpans.READ_LOOKBACK_DAYS] before the grid, so a span that started earlier still shows.
     */
    fun readSpan(month: YearMonth): Pair<LocalDate, LocalDate> =
        span(month).let { (first, last) -> first.minusDays(PAIRING_MARGIN_DAYS) to last.plusDays(PAIRING_MARGIN_DAYS) }

    /**
     * The week rows of [month]. [events] and [activities] may reach past the grid (see [readSpan]): they pair with each
     * other across its edges, but only chips and runs dated on the grid are shown and counted.
     */
    fun build(
        month: YearMonth,
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
    ): List<CalendarWeek> {
        val (first, last) = span(month)
        val byDate = entries(events, activities, workouts, today).groupBy { it.date }
        val runDistance =
            activities
                .filter { it.type in RUN_TYPES }
                .groupBy { it.startDateLocal.toLocalDate() }
                .mapValues { (_, runs) -> runs.sumOf { it.distanceM ?: 0.0 } }
        return generateSequence(first) { it.plusWeeks(1) }
            .takeWhile { it <= last }
            .map { monday ->
                val days =
                    (0L until DayOfWeek.entries.size).map { offset ->
                        val date = monday.plusDays(offset)
                        CalendarDay(date, YearMonth.from(date) == month, date == today, byDate[date].orEmpty())
                    }
                val scheduled = days.flatMap { it.entries }.filter { it.state.planned }
                CalendarWeek(
                    monday = monday,
                    days = days,
                    plannedDistanceM = scheduled.sumOf { it.plannedDistanceM ?: 0.0 },
                    doneDistanceM = days.sumOf { runDistance[it.date] ?: 0.0 },
                    planned = scheduled.size,
                    done = scheduled.count { it.state == EntryState.COMPLETED },
                    missed = scheduled.count { it.state == EntryState.MISSED },
                )
            }.toList()
    }

    /**
     * One chip per event: a WORKOUT in its [CalendarMapper.eventStatuses] state, any other category as a NOTE; plus
     * one UNPLANNED chip per run paired with none of [events].
     */
    fun entries(
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
    ): List<DayEntry> {
        val pairedIds = events.map { it.id }.toSet()
        val planned =
            CalendarMapper.eventStatuses(events, activities, today).map { status ->
                val event = status.event
                val workout = event.planWorkoutId?.let(workouts::get)
                val leaves = workout?.doc?.leaves().orEmpty()
                DayEntry(
                    date = event.date,
                    title = event.name.ifBlank { workout?.name ?: if (event.category == CalendarEvent.WORKOUT) "Workout" else "Note" },
                    state =
                        when {
                            event.category != CalendarEvent.WORKOUT -> EntryState.NOTE
                            status.state == EventState.COMPLETED -> EntryState.COMPLETED
                            status.state == EventState.MISSED -> EntryState.MISSED
                            else -> EntryState.PLANNED
                        },
                    zone = workout?.let { WorkoutClassifier.mainZone(it.doc?.steps.orEmpty()) },
                    race = workout?.let(WorkoutClassifier::isLabelledRace) ?: event.category.startsWith("RACE"),
                    plannedDistanceM = workout?.let { volume(it, leaves, VolumeUnit.DISTANCE_M) { leaf -> leaf.distanceM } },
                    plannedTimeSec = workout?.let { volume(it, leaves, VolumeUnit.TIME_SEC) { leaf -> leaf.durationSec } },
                    event = event,
                    workout = workout,
                    activity = status.activityId?.let { id -> activities.firstOrNull { it.id == id } },
                )
            }
        val unplanned =
            activities
                .filter { it.type in RUN_TYPES && (it.pairedEventId == null || it.pairedEventId !in pairedIds) }
                .map { run ->
                    DayEntry(
                        date = run.startDateLocal.toLocalDate(),
                        title = run.name?.takeIf { it.isNotBlank() } ?: "Run",
                        state = EntryState.UNPLANNED,
                        zone = null,
                        race = run.race,
                        plannedDistanceM = null,
                        plannedTimeSec = null,
                        event = null,
                        workout = null,
                        activity = run,
                    )
                }
        return (planned + unplanned).sortedBy { it.date }
    }

    /** [workout]'s domain volume in [unit], or null when none of its steps states that kind of volume. */
    private fun volume(
        workout: PlanWorkout,
        leaves: List<LeafStep>,
        unit: VolumeUnit,
        stated: (LeafStep) -> Number?,
    ): Double? = if (leaves.none { stated(it) != null }) null else volumeOf(workout.doc?.steps.orEmpty(), unit).takeIf { it > 0 }
}
