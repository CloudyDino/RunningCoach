package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GoalMoveTest {
    @Test
    fun `moves by complete weeks and refuses a long layoff`() {
        assertEquals(GoalLine("Goal 50:00 → 51:30", 3090), GoalMove.line(3000, 3000, listOf(14, 7, 5)))
        assertEquals(GoalLine("Goal 50:00: choose a new race", null), GoalMove.line(3000, 3000, listOf(29)))
        assertEquals(3182, GoalMove.movedSec(3150, 1))
        assertEquals(3183, GoalMove.movedSec(3151, 1))
    }

    @Test
    fun `overlapping history avoids moving a goal twice`() {
        val first = LocalDate(2027, 3, 1)
        val last = LocalDate(2027, 3, 14)
        val stored = GoalBeforeLayoff(first, 3000, last)
        val (line, update) = GoalMove.forStretch(3060, stored, DateStretch(first, last))
        assertEquals(GoalLine("Goal 51:00 stays", null), line)
        assertNull(update)
    }
}
