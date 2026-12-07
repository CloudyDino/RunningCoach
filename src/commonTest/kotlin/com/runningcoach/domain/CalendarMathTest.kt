package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class CalendarMathTest {
    @Test
    fun `weeks start Monday and negative offsets round down`() {
        val monday = LocalDate(2028, 2, 28)
        assertEquals(monday, mondayOnOrBefore(LocalDate(2028, 3, 5)))
        assertEquals(LocalDate(2028, 2, 21), mondayOnOrBefore(LocalDate(2028, 2, 27)))
        assertEquals(
            listOf(-2, -2, -1, 0, 0, 1),
            listOf(19, 20, 27, 28).map { weekIndexFrom(monday, LocalDate(2028, 2, it)) } +
                listOf(LocalDate(2028, 3, 5), LocalDate(2028, 3, 6)).map { weekIndexFrom(monday, it) },
        )
    }

    @Test
    fun `lead-in only includes the six days after folder start`() {
        val monday = LocalDate(2028, 2, 28)
        assertEquals(0, leadInWeeks(monday, null))
        assertEquals(0, leadInWeeks(monday, LocalDate(2028, 2, 27)))
        assertEquals(0, leadInWeeks(monday, monday))
        assertEquals(1, leadInWeeks(monday, LocalDate(2028, 2, 29)))
        assertEquals(1, leadInWeeks(monday, LocalDate(2028, 3, 5)))
        assertEquals(0, leadInWeeks(monday, LocalDate(2028, 3, 6)))
    }

    @Test
    fun `plan weeks count from Monday and default start is strictly after today`() {
        assertEquals(LocalDate(2028, 3, 6), defaultPlanStart(LocalDate(2028, 2, 28)))
        assertEquals(LocalDate(2028, 3, 6), defaultPlanStart(LocalDate(2028, 3, 5)))
        assertEquals(2L, planWeeksBetween(LocalDate(2028, 2, 29), LocalDate(2028, 3, 6)))
        assertEquals(1, planWeeks(LocalDate(2028, 2, 29), LocalDate(2028, 3, 5)))
        assertEquals(0, planWeeks(LocalDate(2028, 3, 6), LocalDate(2028, 3, 5)))
    }
}
