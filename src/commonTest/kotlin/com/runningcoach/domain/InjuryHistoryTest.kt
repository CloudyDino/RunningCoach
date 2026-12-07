package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InjuryHistoryTest {
    @Test
    fun `reports touching the lookback count but future and older reports do not`() {
        val today = LocalDate(2028, 3, 5)
        val start = LocalDate(2027, 12, 12)
        assertTrue(recentInjury(listOf(InjuryReport(LocalDate(2027, 12, 1), "knee", start)), emptyList(), today, 12))
        assertTrue(recentInjury(listOf(InjuryReport(LocalDate(2027, 12, 1), "knee", null)), emptyList(), today, 12))
        assertFalse(recentInjury(listOf(InjuryReport(LocalDate(2027, 12, 1), "knee", LocalDate(2027, 12, 11))), emptyList(), today, 12))
        assertFalse(recentInjury(listOf(InjuryReport(LocalDate(2028, 3, 6), "knee", null)), emptyList(), today, 12))
    }

    @Test
    fun `only restrictive injury spans count`() {
        val today = LocalDate(2028, 3, 5)
        val span = CalendarSpan(1, SpanKind.INJURED, LocalDate(2028, 2, 1), today, "Knee", null)
        assertTrue(recentInjury(emptyList(), listOf(span), today, 12))
        assertFalse(recentInjury(emptyList(), listOf(span.copy(availability = Availability.NORMAL)), today, 12))
        assertFalse(recentInjury(emptyList(), listOf(span.copy(kind = SpanKind.SICK)), today, 12))
    }
}
