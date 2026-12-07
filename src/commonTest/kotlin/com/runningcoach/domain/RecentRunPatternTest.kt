package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecentRunPatternTest {
    private fun run(
        day: Int,
        distance: Double,
    ) = RunActivity("$day", LocalDateTime(2027, 3, day, 7, 0), "Run", distance, 1800, 1800, false, null)

    @Test
    fun `infers long run and usual days from completed weeks`() {
        val runs =
            listOf(
                run(1, 5000.0),
                run(3, 5000.0),
                run(7, 10000.0),
                run(8, 5000.0),
                run(10, 5000.0),
                run(14, 10000.0),
                run(15, 5000.0),
                run(17, 5000.0),
                run(21, 10000.0),
                run(22, 20000.0),
            )
        val today = LocalDate(2027, 3, 22)
        assertEquals(
            RecentRunPattern(3, setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY), DayOfWeek.SUNDAY),
            recentRunPattern(runs, today, emptyList()),
        )
        val sick = CalendarSpan(1, SpanKind.SICK, LocalDate(2027, 3, 8), LocalDate(2027, 3, 8), "Sick", null)
        assertNull(recentRunPattern(runs, today, listOf(sick)))
    }
}
