package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class EventStatusTest {
    @Test
    fun `paired activities take priority and only past workouts are missed`() {
        val past = LocalDate(2027, 3, 1)
        val today = LocalDate(2027, 3, 2)
        val events =
            listOf(
                CalendarEvent(1, CalendarEvent.WORKOUT, past, "Run", null, null),
                CalendarEvent(2, CalendarEvent.WORKOUT, past, "Run", null, null),
                CalendarEvent(3, "NOTE", past, "Note", null, null),
                CalendarEvent(4, CalendarEvent.WORKOUT, today, "Run", null, null),
            )
        val activity = RunActivity("a", LocalDateTime(2027, 3, 1, 7, 0), "Run", 5000.0, 1500, 1500, false, 1)
        val statuses = eventStatuses(events, listOf(activity), today)
        assertEquals(listOf(EventState.COMPLETED, EventState.MISSED, EventState.PLANNED, EventState.PLANNED), statuses.map { it.state })
        assertEquals(listOf("a", null, null, null), statuses.map { it.activityId })
    }
}
