package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class SharedDateFormatTest {
    @Test
    fun `dates retain English display formats across leap days and year boundaries`() {
        assertEquals("Mon 8 Feb", formatShortDate(LocalDate(2027, 2, 8)))
        assertEquals("Tue 1 Dec 2026", formatDisplayDate(LocalDate(2026, 12, 1)))
        assertEquals("Thu 29 Feb 2024", formatDisplayDate(LocalDate(2024, 2, 29)))
        assertEquals("Mon 1 Jan 0001", formatDisplayDate(LocalDate(1, 1, 1)))
    }
}
