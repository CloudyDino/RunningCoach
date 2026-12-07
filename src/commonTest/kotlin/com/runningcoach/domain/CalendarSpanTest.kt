package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class CalendarSpanTest {
    @Test
    fun `spans carry event availability and sort by category then newest start`() {
        val day = LocalDate(2027, 3, 10)
        val events =
            listOf(
                CalendarEvent(1, "SICK", LocalDate(2027, 3, 1), "Flu", null, null, lastDate = day),
                CalendarEvent(2, "INJURED", LocalDate(2027, 3, 3), "Injury", null, null, lastDate = day),
                CalendarEvent(3, "INJURED", day, "Injury", null, null, trainingAvailability = "LIMITED", canTrainSports = listOf("Ride")),
                CalendarEvent(4, "WORKOUT", day, "Run", null, null),
            )
        val covering = EventSpans.covering(EventSpans.spans(events), day)
        assertEquals(listOf(3L, 2L, 1L), covering.map { it.eventId })
        assertEquals(Availability.UNAVAILABLE, covering.first().effectiveAvailability)
        assertEquals(listOf(day), covering.first().days(LocalDate(2027, 3, 1), LocalDate(2027, 3, 11)))
    }
}
