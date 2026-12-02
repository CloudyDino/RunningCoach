package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventState
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.leaves
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

/** What one calendar chip shows: a planned workout and its outcome, or a run with no planned workout. */
enum class EntryState { PLANNED, COMPLETED, MISSED, UNPLANNED }

/**
 * One chip on the month grid. [zone] is the workout's main training zone, null when the workout is unknown;
 * [plannedDistanceM] / [plannedTimeSec] come from the workout's steps; [activity] is the run that completed it.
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
)

data class CalendarDay(
    val date: LocalDate,
    val inMonth: Boolean,
    val isToday: Boolean,
    val entries: List<DayEntry>,
)

/** A Monday–Sunday row with its totals; done counts planned workouts completed, distance counts every run. */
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
    private val QUALITY_ORDER = listOf(Zone.I, Zone.R, Zone.T, Zone.SUB_T, Zone.M)

    /** The first Monday on or before [month]'s first day through the last Sunday on or after its last day. */
    fun span(month: YearMonth): Pair<LocalDate, LocalDate> =
        month.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) to
            month.atEndOfMonth().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))

    /**
     * The week rows of [month]. Each event becomes a chip in its [CalendarMapper.eventStatuses] state; each run not
     * paired with one of [events] becomes an UNPLANNED chip. [workouts] (by id) supply zone and planned volume.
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
        return generateSequence(first) { it.plusWeeks(1) }
            .takeWhile { it <= last }
            .map { monday ->
                val days =
                    (0L until DayOfWeek.entries.size).map { offset ->
                        val date = monday.plusDays(offset)
                        CalendarDay(date, YearMonth.from(date) == month, date == today, byDate[date].orEmpty())
                    }
                val entries = days.flatMap { it.entries }
                val scheduled = entries.filter { it.state != EntryState.UNPLANNED }
                CalendarWeek(
                    monday = monday,
                    days = days,
                    plannedDistanceM = scheduled.sumOf { it.plannedDistanceM ?: 0.0 },
                    doneDistanceM = entries.mapNotNull { it.activity?.distanceM }.sum(),
                    planned = scheduled.size,
                    done = scheduled.count { it.state == EntryState.COMPLETED },
                    missed = scheduled.count { it.state == EntryState.MISSED },
                )
            }.toList()
    }

    /** One chip per event, in its [CalendarMapper.eventStatuses] state, plus one UNPLANNED chip per unpaired run. */
    fun entries(
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
    ): List<DayEntry> {
        val pairedIds = events.map { it.id }.toSet()
        val planned =
            CalendarMapper.eventStatuses(events, activities, today).map { status ->
                val workout = status.event.planWorkoutId?.let(workouts::get)
                DayEntry(
                    date = status.event.date,
                    title = status.event.name.ifBlank { workout?.name ?: "Workout" },
                    state =
                        when (status.state) {
                            EventState.COMPLETED -> EntryState.COMPLETED
                            EventState.MISSED -> EntryState.MISSED
                            EventState.PLANNED -> EntryState.PLANNED
                        },
                    zone = workout?.let(::mainZone),
                    race = workout?.let(WorkoutClassifier::isLabelledRace) ?: status.event.category.startsWith("RACE"),
                    plannedDistanceM = workout?.let(::plannedDistance),
                    plannedTimeSec = workout?.let(::plannedTime),
                    event = status.event,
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

    /** The workout's hardest zone present, else E; strides alone leave an easy run easy. */
    fun mainZone(workout: PlanWorkout): Zone {
        val zones =
            workout.doc
                ?.leaves()
                .orEmpty()
                .map(WorkoutClassifier::leafZone)
                .toSet()
        return QUALITY_ORDER.firstOrNull { it in zones } ?: Zone.E
    }

    private fun plannedDistance(workout: PlanWorkout): Double? =
        workout.doc
            ?.leaves()
            ?.mapNotNull { it.distanceM }
            ?.takeIf { it.isNotEmpty() }
            ?.sum()

    private fun plannedTime(workout: PlanWorkout): Double? =
        workout.doc
            ?.leaves()
            ?.mapNotNull { it.durationSec?.toDouble() }
            ?.takeIf { it.isNotEmpty() }
            ?.sum()
}
