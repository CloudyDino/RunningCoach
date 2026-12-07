package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DateStretchTest {
    @Test
    fun `groups sorted distinct days into inclusive stretches across leap day`() {
        val feb28 = LocalDate(2028, 2, 28)
        val feb29 = LocalDate(2028, 2, 29)
        val mar1 = LocalDate(2028, 3, 1)
        val mar3 = LocalDate(2028, 3, 3)
        val stretches = stretchesOf(listOf(mar3, mar1, feb29, feb28, feb29))

        assertEquals(listOf(DateStretch(feb28, mar1), DateStretch(mar3, mar3)), stretches)
        assertEquals(3, stretches.first().days)
        assertEquals(listOf(feb28, feb29, mar1), stretches.first().dates)
        assertEquals(listOf(mar3), stretches.last().dates)
        assertEquals(emptyList(), stretchesOf(emptyList()))
    }

    @Test
    fun `empty and reversed date ranges preserve desktop behavior`() {
        val first = LocalDate(2027, 3, 3)
        assertEquals(emptyList(), DateStretch(first, LocalDate(2027, 3, 2)).dates)
        assertFailsWith<IllegalArgumentException> { DateStretch(first, LocalDate(2027, 3, 1)).dates }
    }

    @Test
    fun `day differences honor Gregorian leap years on both sides of year zero`() {
        assertEquals(2, daysBetween(LocalDate(2000, 2, 28), LocalDate(2000, 3, 1)))
        assertEquals(1, daysBetween(LocalDate(1900, 2, 28), LocalDate(1900, 3, 1)))
        assertEquals(2, daysBetween(LocalDate(0, 2, 28), LocalDate(0, 3, 1)))
        assertEquals(1, daysBetween(LocalDate(-100, 2, 28), LocalDate(-100, 3, 1)))
        assertEquals(366, daysBetween(LocalDate(-1, 3, 1), LocalDate(0, 3, 1)))
        assertEquals(-366, daysBetween(LocalDate(0, 3, 1), LocalDate(-1, 3, 1)))
    }
}
