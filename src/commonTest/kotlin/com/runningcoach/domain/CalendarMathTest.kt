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
}
