package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownWeekMathTest {
    @Test
    fun `candidate weeks respect plan type and short plans`() {
        assertEquals(listOf(4, 8, 12, 16), downWeekCandidates(3, 17, 17, PlanType.BASE))
        assertEquals(listOf(4, 8, 12), downWeekCandidates(3, 17, 17, PlanType.RACE))
        assertEquals(emptyList(), downWeekCandidates(3, 8, 8, PlanType.BASE))
        assertEquals(emptyList(), downWeekCandidates(null, 17, 17, PlanType.BASE))
    }

    @Test
    fun `size needs a long and easy run above the minimum`() {
        assertEquals(DownWeekSize(20.8, 10), downWeekSize(26.0, 13.0, 1.0, 10))
        assertNull(downWeekSize(24.0, 13.0, 1.0, 10))
        assertNull(downWeekSize(26.0, 12.0, 1.0, 10))
        assertNull(downWeekSize(26.0, null, 1.0, 10))
    }
}
