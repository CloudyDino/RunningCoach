package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate

/** A calendar event; plan events carry the folder and workout they were applied from. */
data class CalendarEvent(
    val id: Long,
    val category: String,
    val date: LocalDate,
    val name: String,
    val planFolderId: Long?,
    val planWorkoutId: Long?,
) {
    companion object {
        /** [category] of a planned workout, as intervals.icu spells it. */
        const val WORKOUT = "WORKOUT"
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
