package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuleTest {
    @Test
    fun `peak checks retain the plan taper in names and problems`() {
        val intent = PlanIntent(taperWeeks = 2)
        val label = "Volume peaks 3 weeks out, then falls every week"
        assertEquals(label, Rule.R5.checkName(intent))
        assertTrue(Rule.namesPeakCheck(label))
        assertEquals("Volume does not peak 3 weeks out, then fall", Rule.problemOf(label))
        assertFalse(Rule.namesPeakCheck("Volume peaks unusually"))
    }

    @Test
    fun `method and plan type restrict rule checks`() {
        assertTrue(Rule.R4.checks(MethodId.DANIELS, PlanType.RACE))
        assertFalse(Rule.R4.checks(MethodId.SINGLES, PlanType.RACE))
        assertFalse(Rule.R4.checks(MethodId.DANIELS, PlanType.BASE))
        assertEquals(Rule.R4, Rule.of(Rule.R4.id))
    }
}
