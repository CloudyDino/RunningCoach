package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RealignInputTest {
    @Test
    fun `only applied plans built for this athlete can be realigned and never post-race`() {
        assertTrue(realignable(PlanType.RACE, Revisable.YES))
        assertTrue(realignable(PlanType.BASE, Revisable.YES))
        assertFalse(realignable(PlanType.POST_RACE, Revisable.YES))
        for (reason in Revisable.entries.filter { it != Revisable.YES }) {
            assertFalse(realignable(PlanType.RACE, reason))
        }
    }
}
