package com.runningcoach.domain

import kotlinx.datetime.LocalDate

enum class EventState { COMPLETED, MISSED, PLANNED }

/** [event]'s state; [activityId] is the paired activity when COMPLETED. */
data class EventStatus(
    val event: CalendarEvent,
    val state: EventState,
    val activityId: String?,
)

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
