package com.runningcoach.ui

import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.EventState
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.eventStatuses
import com.runningcoach.domain.leaves
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.volume
import com.runningcoach.domain.volumeOf
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.format
import kotlinx.datetime.yearMonth
import kotlin.math.abs

/**
 * What one calendar chip shows: a planned workout and its outcome, a run with no planned workout, a calendar event
 * that is neither a workout nor a span (a note or race marker), or an activity the intervals.icu API shares without
 * its type ([UNSHARED], a Strava import), which is never a run. Only [planned] states count as planned runs.
 */
enum class EntryState(
    val planned: Boolean,
) {
    PLANNED(true),
    COMPLETED(true),
    MISSED(true),

    /**
     * A workout of a plan replaced since (a realign's or a revision's old plan), not run on a day a SICK or INJURED span
     * stopped training (QA-19): neither missed nor counted in the week's totals.
     */
    EXCUSED(false),
    UNPLANNED(false),
    NOTE(false),
    UNSHARED(false),
}

/**
 * One chip on the month grid. [zone] is the workout's main training zone, null when the workout is unknown;
 * [plannedDistanceM] / [plannedTimeSec] are the workout's volume as the domain estimates it, each present only when
 * the workout states that kind of volume; [activity] is the run that completed it. A planned workout on a day a LIMITED
 * or UNAVAILABLE SICK or INJURED span covers is [deEmphasised] (AC 28, 29; SPEC AC 20). A workout of the selected plan
 * that is not applied has no event and is [notApplied] (move SPEC AC 11); with it shown, a run that completed a workout
 * event of the athlete's applied plan, which is left out, is [fromAppliedPlan] (AC 12).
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
    val notApplied: Boolean = false,
    val fromAppliedPlan: Boolean = false,
) {
    /** Whether [other] is the same workout or run, possibly rebuilt from newer reads. */
    fun sameAs(other: DayEntry): Boolean =
        when {
            event != null -> other.event?.id == event.id
            notApplied -> other.notApplied && other.workout?.id == workout?.id
            else -> activity != null && other.event == null && other.activity?.id == activity.id
        }
}

/**
 * Whether this is a workout event of a plan other than the one shown (a plan replaced since): linked to a plan folder,
 * yet no workout of the shown folder, nor one a move left without its link ([moved]). Read without the shown folder's
 * workouts, as the athlete switcher reads a week, it is one linked to a folder other than [appliedFolderId].
 */
internal fun DayEntry.ofReplacedPlan(
    moved: Map<Long, Long>,
    appliedFolderId: Long? = null,
): Boolean {
    val e = event ?: return false
    val folder = e.planFolderId ?: return false
    val other = if (appliedFolderId != null) folder != appliedFolderId else workout == null
    return e.category == CalendarEvent.WORKOUT && other && e.id !in moved
}

/**
 * The selected plan [folderId] when it is not the athlete's applied plan, [appliedFolderId], with its workouts and their
 * dates (move SPEC AC 11), and the applied plan's events whose plan link a move dropped, which its record maps
 * ([appliedMoved]): they are that plan's events as its linked ones are (AC 12).
 */
data class UnappliedPlan(
    val folderId: Long,
    val dated: List<Pair<PlanWorkout, LocalDate>>,
    val appliedFolderId: Long? = null,
    val appliedMoved: Set<Long> = emptySet(),
)

/**
 * A SICK, INJURED, HOLIDAY or away span on [date], one of the days it covers. Its [label] is its category, then its
 * [CalendarSpan.labelName] (an event's name, never its description, or an away period's note) unless it only repeats
 * the category, then a LIMITED span's cap; the detail adds the span's [availability]. Its piece of the bar [starts] and
 * [ends] the bar on the span's first and last day, and [showsLabel] on the first day and at the start of each week row it
 * continues into. A NORMAL span is [light], and an away period is [hatched] (AC 21, 22).
 */
data class SpanEntry(
    val span: CalendarSpan,
    val date: LocalDate,
) {
    val label: String
        get() {
            val limit = span.effectiveAvailability.takeIf { it == Availability.LIMITED }?.label(span.capSec)
            // A name that only repeats the type, as the app names what it adds, is left out (availability SPEC AC 58).
            val name = span.labelName?.trim()?.takeUnless { it.equals(span.kind.displayName, ignoreCase = true) }
            return listOfNotNull(span.kind.displayName, name, limit)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
        }

    /** The span's training availability as the detail shows it: `Unavailable`, `Available`, or `Limited · ≤ 30 min`. */
    val availability: String get() = span.effectiveAvailability.label(span.capSec, separator = " · ")

    val light: Boolean get() = !span.restricts

    val hatched: Boolean get() = span.kind == SpanKind.AWAY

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
                "${span.first.format(
                    Dates.weekdayDayMonth,
                )} – ${span.last.format(Dates.weekdayDayMonth)}"
            }
}

/** One grid day: its chips, and the [spans] covering it, INJURED then SICK then HOLIDAY then away. */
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
    fun span(month: YearMonth): Pair<LocalDate, LocalDate> = mondayOnOrBefore(month.firstDay) to sundayOnOrAfter(month.lastDay)

    /** The dates to read events and runs over for [month]'s grid: its [span] widened by [PAIRING_MARGIN_DAYS] each side. */
    fun readSpan(month: YearMonth): Pair<LocalDate, LocalDate> =
        span(month).let { (first, last) -> first.minusDays(PAIRING_MARGIN_DAYS) to last.plusDays(PAIRING_MARGIN_DAYS) }

    /**
     * The week rows of [month]. [events] and [activities] may reach past the grid (see [readSpan]): they pair with each
     * other across its edges, but only chips and runs dated on the grid are shown and counted. A span, the athlete's
     * [awaySpans] among them, shows on every grid day it covers, however long before the grid it started (AC 21, 24, 26);
     * a planned workout is dimmed only under an illness span that restricts training (AC 20). With an [unapplied] plan
     * selected, its workouts show as Not applied chips on their dates in place of every plan's workout events; a run
     * paired with one of those still counts as done, a completed chip on its own date titled as the event, from the
     * applied plan when it is that plan's (move SPEC AC 11, 12). [moved] maps each event whose plan link a move dropped
     * to its workout among [workouts] ([entries], move SPEC AC 132). [walksCounted] is how the plan of [workouts] (and of
     * [unapplied]) measures its volume, as its record says (`walksCountedIn`, COR-1).
     */
    fun build(
        month: YearMonth,
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
        awaySpans: List<CalendarSpan> = emptyList(),
        unapplied: UnappliedPlan? = null,
        moved: Map<Long, Long> = emptyMap(),
        walksCounted: Boolean = false,
        appliedFolderId: Long? = unapplied?.appliedFolderId,
        priorPlanNames: Map<Long, String> = emptyMap(),
        priorPlanCutoff: LocalDate? = null,
    ): List<CalendarWeek> {
        val (first, last) = span(month)
        val hidden =
            if (unapplied ==
                null
            ) {
                emptyMap()
            } else {
                events
                    .filter {
                        it.category == CalendarEvent.WORKOUT &&
                            (it.planFolderId != null || it.id in moved || it.id in unapplied.appliedMoved)
                    }.associateBy { it.id }
            }
        val shown = events.filterNot { it.id in hidden }
        val notApplied =
            unapplied?.dated.orEmpty().map { (workout, date) ->
                workoutEntry(date, workout.name, EntryState.PLANNED, workout, walksCounted = walksCounted).copy(notApplied = true)
            }
        // A run of a left-out workout event is still that workout done, not a run off the plan.
        val runs =
            entries(
                shown,
                activities,
                workouts,
                today,
                moved,
                walksCounted,
                appliedFolderId,
                priorPlanNames,
                priorPlanCutoff,
            ).map { entry ->
                val event = entry.activity?.pairedEventId?.let(hidden::get)
                if (entry.state != EntryState.UNPLANNED || event == null) {
                    entry
                } else {
                    entry.copy(
                        title = event.name.ifBlank { entry.title },
                        state = EntryState.COMPLETED,
                        fromAppliedPlan =
                            unapplied != null &&
                                (event.planFolderId == unapplied.appliedFolderId || event.id in unapplied.appliedMoved),
                    )
                }
            }
        val byDate = (runs + notApplied).groupBy { it.date }
        val spans = EventSpans.spans(events) + awaySpans
        val runDistance =
            activities
                .filter { it.type in RUN_TYPES }
                .groupBy { it.startDateLocal.date }
                .mapValues { (_, runs) -> runs.sumOf { it.distanceM ?: 0.0 } }
        return generateSequence(first) { it.plusWeeks(1) }
            .takeWhile { it <= last }
            .map { monday ->
                val days =
                    (0L until DayOfWeek.entries.size).map { offset ->
                        val date = monday.plusDays(offset)
                        val covering = EventSpans.covering(spans, date)
                        val ill = covering.any { it.dimsPlannedWork }
                        val entries =
                            byDate[date].orEmpty().map { entry ->
                                val dims = entry.state.planned || entry.state == EntryState.EXCUSED
                                if (ill && dims) entry.copy(deEmphasised = true) else entry
                            }
                        CalendarDay(date, date.yearMonth == month, date == today, entries, covering.map { SpanEntry(it, date) })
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
     * One chip per event that is not a span: a WORKOUT in its [eventStatuses] state, any other category
     * as a NOTE on its start date, a race marker among them (AC 27); plus one UNPLANNED chip per run paired with none of
     * [events], and one UNSHARED chip per activity without a type. A chip's workout is the one its event's plan link
     * names, or for an event without one, the one [moved] maps it to (move SPEC AC 132), its volume measured as its plan's
     * record says ([walksCounted], COR-1). A replaced plan's workout missed while ill is [excused]; without [workouts], as
     * the athlete switcher reads a week, a replaced plan's is one linked to a folder other than [appliedFolderId].
     */
    fun entries(
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        workouts: Map<Long, PlanWorkout>,
        today: LocalDate,
        moved: Map<Long, Long> = emptyMap(),
        walksCounted: Boolean = false,
        appliedFolderId: Long? = null,
        priorPlanNames: Map<Long, String> = emptyMap(),
        priorPlanCutoff: LocalDate? = null,
    ): List<DayEntry> {
        val pairedIds = events.map { it.id }.toSet()
        val spans = EventSpans.spans(events)
        val spanIds = spans.map { it.eventId }.toSet()
        val planned =
            eventStatuses(events.filter { it.id !in spanIds }, activities, today).map { status ->
                val event = status.event
                val workout = (event.planWorkoutId ?: moved[event.id])?.let(workouts::get)
                val title =
                    event.name.ifBlank { workout?.name ?: if (event.category == CalendarEvent.WORKOUT) "Workout" else "Note" }
                val priorPlanName =
                    event.planFolderId
                        ?.takeIf { it != appliedFolderId && priorPlanCutoff?.let { cutoff -> event.date < cutoff } == true }
                        ?.let(priorPlanNames::get)
                workoutEntry(
                    date = event.date,
                    title = priorPlanName?.let { "From $it · $title" } ?: title,
                    state =
                        when {
                            event.category != CalendarEvent.WORKOUT -> EntryState.NOTE
                            status.state == EventState.COMPLETED -> EntryState.COMPLETED
                            status.state == EventState.MISSED -> EntryState.MISSED
                            else -> EntryState.PLANNED
                        },
                    workout = workout,
                    event = event,
                    activity = status.activityId?.let { id -> activities.firstOrNull { it.id == id } },
                    walksCounted = walksCounted,
                )
            }
        val unplanned =
            activities
                .filter { it.type in RUN_TYPES && (it.pairedEventId == null || it.pairedEventId !in pairedIds) }
                .map { run ->
                    DayEntry(
                        date = run.startDateLocal.date,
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
        val unshared =
            activities
                .filter { it.type == null }
                .map { activity ->
                    DayEntry(
                        date = activity.startDateLocal.date,
                        title = UNSHARED_TITLE,
                        state = EntryState.UNSHARED,
                        zone = null,
                        race = false,
                        plannedDistanceM = null,
                        plannedTimeSec = null,
                        event = null,
                        workout = null,
                        activity = activity,
                    )
                }
        return excused(planned + unplanned + unshared, spans, moved, appliedFolderId).sortedBy { it.date }
    }

    /**
     * [entries] with each workout of a replaced plan ([ofReplacedPlan]) missed on a day a SICK or INJURED span of [spans]
     * stopped training made [EntryState.EXCUSED], neither missed nor counted (QA-19): the one rule the calendar's weeks and
     * the Dashboard's This-week card, missed counts and athlete switcher all read (COR-2).
     */
    private fun excused(
        entries: List<DayEntry>,
        spans: List<CalendarSpan>,
        moved: Map<Long, Long>,
        appliedFolderId: Long?,
    ): List<DayEntry> =
        entries.map { entry ->
            val ill = EventSpans.covering(spans, entry.date).any { it.dimsPlannedWork }
            if (ill && entry.state == EntryState.MISSED && entry.ofReplacedPlan(moved, appliedFolderId)) {
                entry.copy(state = EntryState.EXCUSED)
            } else {
                entry
            }
        }

    /** A chip of [workout] on [date] in [state]: its zone, race mark and volumes from the workout, [event] and [activity] as given. */
    private fun workoutEntry(
        date: LocalDate,
        title: String,
        state: EntryState,
        workout: PlanWorkout?,
        event: CalendarEvent? = null,
        activity: RunActivity? = null,
        walksCounted: Boolean = false,
    ): DayEntry {
        val leaves = workout?.doc?.leaves().orEmpty()
        return DayEntry(
            date = date,
            title = title,
            state = state,
            zone = workout?.let { WorkoutClassifier.mainZone(it.doc?.steps.orEmpty()) },
            race = workout?.let(WorkoutClassifier::isLabelledRace) ?: event?.category?.startsWith("RACE") ?: false,
            // A workout of another folder, as a replaced plan's, is read from its event's planned distance, so the week's
            // planned distance counts every workout its planned count does (QA-19).
            plannedDistanceM =
                workout?.let { volume(it, leaves, VolumeUnit.DISTANCE_M, walksCounted) { leaf -> leaf.distanceM } }
                    ?: event?.takeIf { it.category == CalendarEvent.WORKOUT }?.let { it.distanceM ?: it.distanceTargetM },
            plannedTimeSec =
                workout?.let { volume(it, leaves, VolumeUnit.TIME_SEC, walksCounted) { leaf -> leaf.durationSec } }
                    ?: event
                        ?.takeIf { it.isNonRunWorkout }
                        ?.let { eventDuration(it, walksCounted) },
            event = event,
            workout = workout,
            activity = activity,
        )
    }

    /** A non-run calendar event's known duration, read from intervals.icu's parsed workout steps. */
    private fun eventDuration(
        event: CalendarEvent,
        walksCounted: Boolean,
    ): Double? {
        val leaves = event.doc?.leaves().orEmpty()
        return if (leaves.none { it.durationSec != null }) {
            null
        } else {
            volumeOf(event.doc?.steps.orEmpty(), VolumeUnit.TIME_SEC, walksCounted).takeIf { it > 0 }
        }
    }

    /**
     * [workout]'s domain volume in [unit], its walks counted or not as [walksCounted], or null when none of its steps
     * states that kind of volume.
     */
    private fun volume(
        workout: PlanWorkout,
        leaves: List<LeafStep>,
        unit: VolumeUnit,
        walksCounted: Boolean,
        stated: (LeafStep) -> Number?,
    ): Double? =
        if (leaves.none { stated(it) != null }) null else volumeOf(workout.doc?.steps.orEmpty(), unit, walksCounted).takeIf { it > 0 }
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

/** The zones whose work a done workout is held to its pace for: everything harder than easy running. */
private val PACED_WORK_ZONES = setOf(Zone.M, Zone.SUB_T, Zone.T, Zone.I, Zone.R)

/** The interval type intervals.icu gives a run's efforts, as against its recoveries. */
private const val WORK_INTERVAL_TYPE = "WORK"

/** How far past its pace band a workout's work may run, in seconds per mile, and still count as on target. */
internal const val PACE_MISS_TOLERANCE_SEC = 5.0

/**
 * How far a done workout's work ran off its planned pace, in seconds per mile from the nearer edge of its band: negative
 * when faster, positive when slower. The work is the run's WORK intervals, held to the band its main-zone steps span;
 * null for an easy run, a workout with no paced main-zone steps, a run with no recorded work, or work within
 * [PACE_MISS_TOLERANCE_SEC] of the band.
 */
val DayEntry.paceMissSecPerMi: Double?
    get() {
        if (state != EntryState.COMPLETED || zone !in PACED_WORK_ZONES) return null
        val bands =
            workout
                ?.doc
                ?.leaves()
                .orEmpty()
                .filter { WorkoutClassifier.leafZone(it) == zone }
                .mapNotNull { it.pace }
        val work = activity?.intervals.orEmpty().filter { it.type == WORK_INTERVAL_TYPE && it.distanceM > 0 }
        val miles = work.sumOf { it.distanceM } / METERS_PER_MILE
        if (bands.isEmpty() || miles <= 0) return null
        val pace = work.sumOf { it.elapsedTimeSec } / miles
        val fast = bands.minOf { it.fastSecPerMi }
        val slow = bands.maxOf { it.slowSecPerMi }
        val miss =
            when {
                pace < fast -> pace - fast
                pace > slow -> pace - slow
                else -> 0.0
            }
        return miss.takeIf { abs(it) > PACE_MISS_TOLERANCE_SEC }
    }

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
