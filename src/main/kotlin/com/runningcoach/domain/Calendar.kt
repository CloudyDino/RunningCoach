package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * The Monday on or before [date]: the first day of its Monday-to-Sunday week, and the folder start intervals.icu dates
 * a plan starting on [date] from (SPEC AC 129).
 */
fun mondayOnOrBefore(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** Days in a Monday-to-Sunday week. */
const val DAYS_PER_WEEK = 7

/** [date]'s week index counted from the Monday [folderStart]: 0 for that week, negative before it. */
fun weekIndexFrom(
    folderStart: LocalDate,
    date: LocalDate,
): Int = Math.floorDiv(ChronoUnit.DAYS.between(folderStart, date), DAYS_PER_WEEK.toLong()).toInt()

/** The days [first] through [last] inclusive: an away stretch, a layoff, or what a return window follows. */
data class DateStretch(
    val first: LocalDate,
    val last: LocalDate,
) {
    val days: Int get() = ChronoUnit.DAYS.between(first, last).toInt() + 1

    /** Every date of the stretch, [first] to [last]. */
    val dates: List<LocalDate> get() = first.datesUntil(last.plusDays(1)).toList()
}

/** [dates] grouped into maximal stretches of consecutive days, earliest first. */
fun stretchesOf(dates: Collection<LocalDate>): List<DateStretch> {
    val stretches = mutableListOf<DateStretch>()
    for (date in dates.toSortedSet()) {
        val last = stretches.lastOrNull()
        if (last != null && last.last.plusDays(1) == date) {
            stretches[stretches.lastIndex] = last.copy(last = date)
        } else {
            stretches += DateStretch(date, date)
        }
    }
    return stretches
}

/**
 * A calendar event covering [date] through [lastDate] inclusive; plan events carry the folder and workout they were
 * applied from.
 */
data class CalendarEvent(
    val id: Long,
    val category: String,
    val date: LocalDate,
    val name: String,
    val planFolderId: Long?,
    val planWorkoutId: Long?,
    val lastDate: LocalDate = date,
    val description: String? = null,
    /** intervals.icu `training_availability`, as sent; null when the event has none. */
    val trainingAvailability: String? = null,
    val maxTrainingTimeSec: Int? = null,
    val canTrainSports: List<String>? = null,
    val type: String? = null,
    val distanceM: Double? = null,
    val distanceTargetM: Double? = null,
    /** A WORKOUT event's steps as intervals.icu parsed them; null when it parsed none. */
    val doc: WorkoutDoc? = null,
) {
    companion object {
        /** [category] of a planned workout, as intervals.icu spells it. */
        const val WORKOUT = "WORKOUT"

        /** [category] of the athlete's goal races, in priority order, as intervals.icu spells them (SPEC AC 150). */
        const val RACE_A = "RACE_A"
        const val RACE_B = "RACE_B"
        const val RACE_C = "RACE_C"
    }
}

/**
 * A multi-day calendar category; an [illness] span is SICK or INJURED, and whether it stops training is its
 * availability ([CalendarSpan.stopsTraining]). AWAY is an away period kept in the app's preferences, never an
 * intervals.icu category.
 */
enum class SpanKind(
    val illness: Boolean,
) {
    SICK(true),
    INJURED(true),
    HOLIDAY(false),
    AWAY(false),
}

/**
 * A SICK, INJURED or HOLIDAY event's covered days, or a preferences away period's, [first] through [last] inclusive;
 * [note] is its description. [availability], [capSec] and [canTrainSports] are its training availability (SPEC D12).
 */
data class CalendarSpan(
    val eventId: Long,
    val kind: SpanKind,
    val first: LocalDate,
    val last: LocalDate,
    val name: String,
    val note: String?,
    val availability: Availability = Availability.UNAVAILABLE,
    val capSec: Int? = null,
    val canTrainSports: List<String>? = null,
) {
    /** [availability] as it applies to running (AC 12). */
    val effectiveAvailability: Availability get() = Availabilities.effective(availability, canTrainSports)

    /** Whether the span is an illness that stops training: SICK or INJURED and UNAVAILABLE (AC 17, 18). */
    val stopsTraining: Boolean get() = kind.illness && effectiveAvailability == Availability.UNAVAILABLE

    /** Whether the span restricts training on its days: LIMITED or UNAVAILABLE (AC 15, 16, 19). */
    val restricts: Boolean get() = effectiveAvailability != Availability.NORMAL

    /** How the calendar names the span after its category: the event's name, or an away period's note, as it has no name. */
    val labelName: String? get() = if (kind == SpanKind.AWAY) note else name

    /**
     * Whether planned workouts on the span's days show dimmed: an illness span that restricts training, LIMITED or
     * UNAVAILABLE (SPEC AC 20). A NORMAL illness span, a holiday and an away period dim nothing.
     */
    val dimsPlannedWork: Boolean get() = kind.illness && restricts

    /** How notes name the span: an away period has no event name. */
    val noteName: String get() = if (kind == SpanKind.AWAY) AWAY_NOTE_NAME else name

    /** Whether [date] is one of the covered days. */
    fun covers(date: LocalDate): Boolean = date in first..last

    /** The covered days from [from] through [to], in order; none when the span lies outside them. */
    fun days(
        from: LocalDate,
        to: LocalDate,
    ): List<LocalDate> {
        val last = minOf(last, to)
        return generateSequence(maxOf(first, from)) { it.plusDays(1) }.takeWhile { it <= last }.toList()
    }

    private companion object {
        const val AWAY_NOTE_NAME = "your away period"
    }
}

/** Covered ranges of multi-day calendar events. */
object EventSpans {
    /** How far before a window's start events are read, so a long span that began earlier is still seen (AC 148). */
    const val READ_LOOKBACK_DAYS = 365L

    /** `YYYY-MM-DD` prefix of an `end_date_local` timestamp. */
    private const val DATE_LENGTH = 10

    // Which of several spans on one day comes first: INJURED, then SICK, then HOLIDAY, then AWAY, then the latest to start.
    private val KIND_ORDER = listOf(SpanKind.INJURED, SpanKind.SICK, SpanKind.HOLIDAY, SpanKind.AWAY)
    private val EVENT_KINDS = listOf(SpanKind.SICK, SpanKind.INJURED, SpanKind.HOLIDAY)
    private val PRECEDENCE = compareBy<CalendarSpan> { KIND_ORDER.indexOf(it.kind) }.thenByDescending { it.first }

    /** The [spans] covering [date], INJURED first, then SICK, then HOLIDAY, then AWAY, each kind latest start first. */
    fun covering(
        spans: List<CalendarSpan>,
        date: LocalDate,
    ): List<CalendarSpan> = spans.filter { it.covers(date) }.sortedWith(PRECEDENCE)

    /**
     * The last day covered by an event starting [start] whose exclusive end is [endDateLocal] (AC 21); a missing end,
     * or one on or before [start], covers [start] alone (AC 22, 23). A timed end after midnight still covers its own day.
     */
    fun lastCoveredDay(
        start: LocalDate,
        endDateLocal: String?,
    ): LocalDate {
        val end = endDateLocal ?: return start
        val endDate = LocalDate.parse(end.take(DATE_LENGTH))
        val midnight = end.drop(DATE_LENGTH).none { it in '1'..'9' }
        return maxOf(if (midnight) endDate.minusDays(1) else endDate, start)
    }

    /** [events] whose covered range overlaps [from] through [to] inclusive (AC 148). */
    fun overlapping(
        events: List<CalendarEvent>,
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent> = events.filter { it.date <= to && it.lastDate >= from }

    /**
     * One span per SICK, INJURED or HOLIDAY event, in event order, carrying the event's training availability (AC 8,
     * 9); no event category is ever an AWAY span.
     */
    fun spans(events: List<CalendarEvent>): List<CalendarSpan> =
        events.mapNotNull { event ->
            EVENT_KINDS.firstOrNull { it.name == event.category }?.let { kind ->
                CalendarSpan(
                    event.id,
                    kind,
                    event.date,
                    event.lastDate,
                    event.name,
                    event.description,
                    Availabilities.parse(event.trainingAvailability),
                    event.maxTrainingTimeSec,
                    event.canTrainSports,
                )
            }
        }
}

/** A folder's workouts on the calendar, or why they cannot be dated. */
sealed interface FolderCalendar {
    /** Each workout with its date, in folder order. */
    data class Aligned(
        val dated: List<Pair<PlanWorkout, LocalDate>>,
    ) : FolderCalendar

    data class Misaligned(
        val error: String,
    ) : FolderCalendar
}

enum class EventState { COMPLETED, MISSED, PLANNED }

/** [event]'s state; [activityId] is the paired activity when COMPLETED. */
data class EventStatus(
    val event: CalendarEvent,
    val state: EventState,
    val activityId: String?,
)

/** Places plan folders and planned events on the calendar. */
object CalendarMapper {
    /** [workouts] dated at [folder]'s start plus `day` (AC 5); a missing or non-Monday start dates none (AC 6). */
    fun folderCalendar(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
    ): FolderCalendar {
        val start = folder.startDate
        return when {
            start == null -> FolderCalendar.Misaligned("Folder '${folder.name}' (${folder.id}) has no start date")
            start.dayOfWeek != DayOfWeek.MONDAY ->
                FolderCalendar.Misaligned("Folder '${folder.name}' (${folder.id}) starts on ${start.dayOfWeek}, $start, not a Monday")
            else -> FolderCalendar.Aligned(workouts.map { it to start.plusDays(it.day.toLong()) })
        }
    }

    /**
     * Each of [events]' state: COMPLETED when an activity is paired with it (AC 7), MISSED for an unpaired WORKOUT
     * dated before [today] (AC 8), else PLANNED.
     */
    fun eventStatuses(
        events: List<CalendarEvent>,
        activities: List<RunActivity>,
        today: LocalDate,
    ): List<EventStatus> {
        val pairedActivity = activities.filter { it.pairedEventId != null }.associateBy { it.pairedEventId }
        return events.map { event ->
            val activity = pairedActivity[event.id]
            when {
                activity != null -> EventStatus(event, EventState.COMPLETED, activity.id)
                event.category == CalendarEvent.WORKOUT && event.date < today -> EventStatus(event, EventState.MISSED, null)
                else -> EventStatus(event, EventState.PLANNED, null)
            }
        }
    }
}
