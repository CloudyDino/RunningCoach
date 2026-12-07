package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CalendarPlanNotesTest {
    @Test
    fun `race day notes use the first unavailable covering span`() {
        val first = LocalDate(2026, 12, 30)
        val last = LocalDate(2027, 1, 2)
        val normal = CalendarSpan(1, SpanKind.SICK, first, last, "Cold", null, Availability.NORMAL)
        val away = CalendarSpan(2, SpanKind.AWAY, first, last, "", "Travel")
        val sick = CalendarSpan(3, SpanKind.SICK, first, last, "Flu", null)
        assertEquals(
            "Race day is inside Flu (30 Dec – 2 Jan); the race stays on race day.",
            CalendarPlanNotes.raceDayNote(listOf(normal, away, sick), last),
        )
        assertNull(CalendarPlanNotes.raceDayNote(listOf(normal), first))
        assertNull(CalendarPlanNotes.raceDayNote(listOf(sick), LocalDate(2027, 1, 3)))
        assertEquals(
            "Race day is inside your away period (30 Dec – 2 Jan); the race stays on race day.",
            CalendarPlanNotes.raceDayInside(away),
        )
    }

    @Test
    fun `recovery handoff names the last day`() {
        assertEquals(
            "Your recovery runs to 29 Feb. Continue with a new plan from then.",
            CalendarPlanNotes.handOff(LocalDate(2028, 2, 29)),
        )
    }
}
