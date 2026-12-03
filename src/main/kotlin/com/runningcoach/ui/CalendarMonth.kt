package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.EventState
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.leaves
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.volume
import com.runningcoach.domain.volumeOf
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

/**
 * What one calendar chip shows: a planned workout and its outcome, a run with no planned workout, or a calendar event
 * that is neither a workout nor a span (a note or race marker). Only [planned] states count as planned runs.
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
 * the workout states that kind of volume; [activity] is the run that completed it. A planned workout on a day a SICK or
 * INJURED span covers is [deEmphasised] (AC 28, 29).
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
    val deEmphasised: Boolean = false,
) {
    /** Whether [other] is the same workout or run, possibly rebuilt from newer reads. */
    fun sameAs(other: DayEntry): Boolean =
        if (event != null) other.event?.id == event.id else activity != null && other.event == null && other.activity?.id == activity.id
}

/**
 * A SICK, INJURED or HOLIDAY span on [date], one of the days it covers, labelled by its category and name, never as a
 * note (AC 25). Its piece of the bar [starts] and [ends] the bar on the span's first and last day, and [showsLabel] on
 * the first day and at the start of each week row it continues into.
 */
data class SpanEntry(
    val span: CalendarSpan,
    val date: LocalDate,
) {
    val label: String get() = listOf(span.kind.displayName, span.name).filter { it.isNotBlank() }.joinToString(" · ")

    val starts: Boolean get() = date == span.first

    val ends: Boolean get() = date == span.last

    val showsLabel: Boolean get() = starts || date.dayOfWeek == DayOfWeek.MONDAY

    /** The detail's title: the event name, else its category. */
    val title: String get() = span.name.ifBlank { span.kind.displayName }

    /** The event's description as the detail shows it, null when blank. */
    val note: String? get() = span.note?.trim()?.takeIf { it.isNotEmpty() }

    /** The span's covered days as the detail shows them: one day, or its first through its last (AC 30). */
    val dates: String
        get() =
            if (span.first == span.last) {
                span.first.format(Dates.weekdayDayMonth)
            } else {
                "${span.first.format(Dates.weekdayDayMonth)} – ${span.last.format(Dates.weekdayDayMonth)}"
            }
}

/** One grid day: its chips, and the [spans] covering it, INJURED then SICK then HOLIDAY. */
data class CalendarDay(
    val date: LocalDate,
    val inMonth: Boolean,
    val isToday: Boolean,
    val entries: List<DayEntry>,
    val spans: List<SpanEntry> = emptyList(),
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
        mondayOnOrBefore(month.atDay(1)) to
            month.atEndOfMonth().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))

    /** The dates to read events and runs over for [month]'s grid: its [span] widened by [PAIRING_MARGIN_DAYS] each side. */
    fun readSpan(month: YearMonth): Pair<LocalDate, LocalDate> =
        span(month).let { (first, last) -> first.minusDays(PAIRING_MARGIN_DAYS) to last.plusDays(PAIRING_MARGIN_DAYS) }

    /**
     * The week rows of [month]. [events] and [activities] may reach past the grid (see [readSpan]): they pair with each
     * other across its edges, but only chips and runs dated on the grid are shown and counted. A span shows on every
     * grid day it covers, however long before the grid it started (AC 24, 26).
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
        val spans = EventSpans.spans(events)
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
                        val covering = EventSpans.covering(spans, date)
                        val ill = covering.any { it.kind.illness }
                        val entries = byDate[date].orEmpty().map { if (ill && it.state.planned) it.copy(deEmphasised = true) else it }
                        CalendarDay(date, YearMonth.from(date) == month, date == today, entries, covering.map { SpanEntry(it, date) })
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
     * One chip per event that is not a span: a WORKOUT in its [CalendarMapper.eventStatuses] state, any other category
     * as a NOTE on its start date, a race marker among them (AC 27); plus one UNPLANNED chip per run paired with none of
     * [events].
     */
    fun entries(
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
    ): List<DayEntry> {
        val pairedIds = events.map { it.id }.toSet()
        val spanIds = EventSpans.spans(events).map { it.eventId }.toSet()
        val planned =
            CalendarMapper.eventStatuses(events.filter { it.id !in spanIds }, activities, today).map { status ->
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

/**
 * One line of a workout's step list: the [zone] of its work, what it is ([label], for example `2 mi warm up` or
 * `2 × 15 min T, 3 min jog`) and its work's [pace] target; [zone] is null only for an empty repeat block.
 */
data class StepRow(
    val zone: Zone?,
    val label: String,
    val pace: String?,
)

/**
 * [doc]'s top-level steps with amounts and paces in [units]: a repeat block is one row, `N ×` its steps, zoned and
 * paced by its first step that is not a recovery (SPEC AC 104, 109).
 */
fun stepRows(
    doc: WorkoutDoc?,
    units: Units,
): List<StepRow> =
    doc?.steps.orEmpty().map { node ->
        when (node) {
            is LeafStep -> StepRow(WorkoutClassifier.leafZone(node), stepText(node, units), paceText(node, units))
            is RepeatBlock -> {
                val work = node.steps.firstOrNull { it.intensity != StepIntensity.REST } ?: node.steps.firstOrNull()
                StepRow(
                    work?.let(WorkoutClassifier::leafZone),
                    "${node.reps} × ${node.steps.joinToString(", ") { stepText(it, units) }}",
                    work?.let { paceText(it, units) },
                )
            }
        }
    }

/** [step]'s amount then its label (`2 mi warm up`, `20 s strides`); its intensity when it has neither. */
private fun stepText(
    step: LeafStep,
    units: Units,
): String {
    val distance = step.distanceM
    val seconds = step.durationSec
    val amount =
        when {
            distance != null -> "${formatDecimal(units.of(distance))} ${units.distanceLabel}"
            seconds == null -> null
            seconds < SECONDS_PER_MINUTE -> "$seconds s"
            seconds % SECONDS_PER_MINUTE == 0 -> "${seconds / SECONDS_PER_MINUTE} min"
            else -> formatDuration(seconds.toLong())
        }
    val label = step.label?.trim()?.takeIf { it.isNotEmpty() }
    return listOfNotNull(amount, label).joinToString(" ").ifEmpty { step.intensity.wire }
}

/**
 * [doc]'s steps in the order they are run, repeats expanded, each as its zone and its time in seconds (a distance step
 * timed at its pace band's middle): the blocks of the drawer's workout profile (SPEC AC 109). A step with neither a
 * time nor a paced distance has no block.
 */
fun profileBars(doc: WorkoutDoc?): List<Pair<Zone, Double>> =
    doc
        ?.leaves()
        .orEmpty()
        .map { WorkoutClassifier.leafZone(it) to it.volume(VolumeUnit.TIME_SEC) }
        .filter { it.second > 0 }

/**
 * The entry the docked drawer shows before any is chosen (CA-12): when [weeks] hold [today], today's first planned
 * workout, else the next one on the grid; null when the grid does not hold today or nothing is planned from it.
 */
fun defaultEntry(
    weeks: List<CalendarWeek>,
    today: LocalDate,
): DayEntry? {
    val days = weeks.flatMap { it.days }
    if (days.none { it.isToday }) return null
    return days.filter { it.date >= today }.flatMap { it.entries }.firstOrNull { it.state.planned }
}

private fun paceText(
    step: LeafStep,
    units: Units,
): String? = step.pace?.let { units.paceRange(it.fastSecPerMi, it.slowSecPerMi) }
