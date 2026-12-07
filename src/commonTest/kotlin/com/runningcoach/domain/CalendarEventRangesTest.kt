package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CalendarEventRangesTest {
    @Test
    fun `exclusive midnight ends before their date while timed ends cover their date`() {
        val start = LocalDate(2024, 2, 28)
        assertEquals(start, CalendarEventRanges.lastCoveredDay(start, null))
        assertEquals(start, CalendarEventRanges.lastCoveredDay(start, "2024-02-28T00:00:00"))
        assertEquals(start, CalendarEventRanges.lastCoveredDay(start, "2024-02-29T00:00:00"))
        assertEquals(LocalDate(2024, 2, 29), CalendarEventRanges.lastCoveredDay(start, "2024-02-29T00:01:00"))
        assertEquals(LocalDate(2024, 2, 29), CalendarEventRanges.lastCoveredDay(start, "2024-03-01T00:00:00"))
        assertFailsWith<IllegalArgumentException> { CalendarEventRanges.lastCoveredDay(start, "2024-02-30T00:00:00") }
    }

    @Test
    fun `overlap includes both boundaries and excludes events outside`() {
        val first = LocalDate(2027, 3, 10)
        val last = LocalDate(2027, 3, 20)
        val events =
            listOf(
                CalendarEvent(1, "SICK", LocalDate(2027, 3, 1), "Sick", null, null, lastDate = first),
                CalendarEvent(2, "SICK", last, "Sick", null, null),
                CalendarEvent(3, "SICK", LocalDate(2027, 3, 9), "Sick", null, null),
                CalendarEvent(4, "SICK", LocalDate(2027, 3, 21), "Sick", null, null),
            )
        assertEquals(listOf(1L, 2L), CalendarEventRanges.overlapping(events, first, last).map { it.id })
    }
}
