package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The plan builder's note that a plan starts its long runs below the runner's recent longest run (QA-27). */
class PlanNotesTest {
    /** A 12-week Daniels 10K at the default ceiling for a runner at [weekly] mi a week whose longest recent run is [longest]. */
    private fun plan(
        weekly: Double,
        longest: Double,
        type: PlanType = PlanType.RACE,
    ): GeneratedPlan {
        val request =
            PlanFixtures.request(
                DANIELS,
                runsPerWeek = 3,
                ceiling = null,
                currentVolume = mi(weekly),
                recentLongestRun = mi(longest),
                planType = type,
            )
        return PlanFixtures.generate(request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request)))
    }

    private fun note(plan: GeneratedPlan) = PlanNotes.longRunStart(plan) { formatVolume(DANIELS, it) }

    private fun week1Longest(plan: GeneratedPlan): Double {
        val week1 = plan.weeks.first { it.fullWeek == 1 }.index
        return plan.workouts.filter { it.weekIndex == week1 }.maxOf { it.volume }
    }

    @Test
    fun `QA-27 a plan whose week-1 long run is below the recent longest run says it starts below it and builds up`() {
        // 6 mi a week over 3 runs with a 3 mi long run: week 1's long run starts at the 2 mi baseline.
        val plan = plan(6.0, 3.0)

        assertEquals(true, week1Longest(plan) < mi(3.0) - 1e-6, "${week1Longest(plan)}")
        assertEquals("Long runs start below your recent 3.0 mi and build up.", note(plan))
    }

    @Test
    fun `QA-27 no note when week 1 already holds the recent longest run, or for a Maintenance plan, which does not build`() {
        val plan = plan(6.0, 3.0)
        val held = plan(6.0, week1Longest(plan) / METERS_PER_MILE)

        assertNull(note(held), "week 1's ${week1Longest(held)} m against ${held.spec.basis.recentLongestRun}")
        assertNull(note(plan(6.0, 3.0, PlanType.MAINTENANCE)))
    }
}
