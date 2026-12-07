package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanLevelsCoreTest {
    @Test
    fun `stored levels take precedence even without a basis`() {
        val levels = WeekLevels(10.0, listOf(12.0, 14.0))
        assertEquals(levels, planLevels(PlanIntent(levels = levels), null, 3, DanielsMethod(), null, 5, 1))
        assertNull(planLevels(PlanIntent(), null, 3, DanielsMethod(), null, 5, 1))
    }

    @Test
    fun `fallback derives levels for the full weeks`() {
        val basis = ProgressionBasis(currentVolume = 20_000.0)
        val method = DanielsMethod()
        val step = ProgressionRule.perSessionStep(method.volumeUnit, null)
        val result = planLevels(PlanIntent(), basis, 3, method, null, 5, 1)
        assertEquals(WeekLevels(20_000.0, ProgressionRule.levels(20_000.0, basis.regainVolume, 3, step, 4)), result)
    }
}
