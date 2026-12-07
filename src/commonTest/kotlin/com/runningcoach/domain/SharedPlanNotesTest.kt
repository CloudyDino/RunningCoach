package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SharedPlanNotesTest {
    @Test
    fun `long run note respects the plan type and recent longest run`() {
        val start = LocalDate(2027, 3, 1)
        val goal = PlanGoal.Base(10)
        val spec =
            PlanSpec(
                name = "Synthetic plan",
                method = DanielsMethod(),
                startDate = start,
                goal = goal,
                weeks = goal.weeks(start),
                runsPerWeek = 3,
                unavailableDays = emptySet(),
                longRunDay = DayOfWeek.SUNDAY,
                volumeCeiling = 15 * METERS_PER_MILE,
                anchorVdot = 40.0,
                currentVolume = 6 * METERS_PER_MILE,
                basis = ProgressionBasis(currentVolume = 6 * METERS_PER_MILE, recentLongestRun = 20 * METERS_PER_MILE),
            )
        val plan = PlanGenerator.generate(spec)
        val format = { volume: Double -> formatVolume(spec.method, volume) }
        assertEquals("Long runs start below your recent 20.0 mi and build up.", PlanNotes.longRunStart(plan, format))
        assertNull(PlanNotes.longRunStart(plan.copy(intent = plan.intent.copy(planType = PlanType.MAINTENANCE)), format))
        assertNull(PlanNotes.longRunStart(plan.copy(spec = spec.copy(basis = spec.basis.copy(recentLongestRun = null))), format))
    }
}
