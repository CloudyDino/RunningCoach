package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanGoalTest {
    @Test
    fun `race and base count the partial starting week`() {
        val start = LocalDate(2028, 2, 29)
        val race = PlanGoal.Race(LocalDate(2028, 3, 12), TEN_K_M)
        assertEquals(2, race.weeks(start))
        assertEquals(LocalDate(2028, 3, 12), race.lastDay(start))

        val base = PlanGoal.Base(6)
        assertEquals(7, base.weeks(start))
        assertEquals(LocalDate(2028, 4, 16), base.lastDay(start))
        assertEquals(17, PlanGoal.Maintenance.weeks(start))
    }

    @Test
    fun `post-race goal ends on its recovery day and missing race remains incomplete`() {
        val recovery = RecoveryRace(LocalDate(2028, 3, 5), TEN_K_M)
        val goal = PlanGoalInput.PostRace(recovery, null).goal()
        assertEquals(LocalDate(2028, 3, 12), goal?.lastDay(LocalDate(2028, 3, 6)))
        assertNull(PlanGoalInput.Race(null, TEN_K_M).goal())
    }
}
