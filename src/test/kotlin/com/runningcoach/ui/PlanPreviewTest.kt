package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class PlanPreviewTest {
    private fun plan(
        method: TrainingMethod,
        start: DayOfWeek,
    ): GeneratedPlan {
        val request = PlanFixtures.requestAtMiles(method, 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, start)
        return PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)
    }

    @Test
    fun `a lead-in with no runs reads as rest until the first full week's Monday (RR-1)`() {
        // Singles 5 mi over 5 runs: a run's share of week 1 is 10 min, under 20 min, so the Saturday lead-in keeps none.
        val plan = plan(SinglesMethod(), DayOfWeek.SATURDAY)
        val monday = plan.spec.folderStart.plusWeeks(1)

        assertEquals(emptyList(), plan.workouts.filter { it.weekIndex == 0 })
        assertEquals(DayOfWeek.MONDAY, monday.dayOfWeek)
        assertEquals("Lead-in: rest, plan starts Monday ${monday.format(Dates.dayMonth)}", emptyLeadInLabel(plan))
    }

    @Test
    fun `a lead-in with a run, or a plan with no lead-in, has no rest label`() {
        assertNull(emptyLeadInLabel(plan(DanielsMethod(), DayOfWeek.SATURDAY)))
        assertNull(emptyLeadInLabel(plan(SinglesMethod(), DayOfWeek.MONDAY)))
    }
}
