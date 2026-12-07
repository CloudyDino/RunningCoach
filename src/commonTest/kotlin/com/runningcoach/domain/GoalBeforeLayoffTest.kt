package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GoalBeforeLayoffTest {
    @Test
    fun overlapIncludesSharedBoundaryDaysButNotAdjacentDays() {
        val saved = GoalBeforeLayoff(LocalDate(2026, 12, 30), 3000, LocalDate(2027, 1, 2))
        assertTrue(saved.overlaps(LocalDate(2026, 12, 29), LocalDate(2026, 12, 30)))
        assertTrue(saved.overlaps(LocalDate(2027, 1, 2), LocalDate(2027, 1, 5)))
        assertFalse(saved.overlaps(LocalDate(2026, 12, 1), LocalDate(2026, 12, 29)))
        assertFalse(saved.overlaps(LocalDate(2027, 1, 3), LocalDate(2027, 1, 5)))
    }
}
