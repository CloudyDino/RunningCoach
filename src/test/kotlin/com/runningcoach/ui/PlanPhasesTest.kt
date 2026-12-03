package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlannedWeek
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.ui.theme.DarkExtended
import com.runningcoach.ui.theme.LightExtended
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlanPhasesTest {
    private fun plan(method: com.runningcoach.domain.TrainingMethod) =
        PlanFixtures.plan(PlanFixtures.request(method, weeks = 16, raceDistanceM = HALF_MARATHON_M), ceilingFactor = 1.5)

    private fun method(name: String) = if (name == "DANIELS") DanielsMethod() else SinglesMethod()

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 116 a generated plan's bars take the generator's own phases, a lead-in as Base`(method: String) {
        val plan = plan(method(method))

        assertEquals(plan.weeks.map { it.phase ?: PlanPhaseName.BASE }, phasesFor(plan))
        assertEquals(plan.spec.peakWeekIndex, phasesFor(plan).indexOf(PlanPhaseName.PEAK))
        assertEquals(PlanPhaseName.TAPER, phasesFor(plan).last())
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 82 a down week's bar is the hairline colour, and no other week's is`(method: String) {
        val plan = plan(method(method))
        val down = PlannedWeek(index = 4, fullWeek = 5, phase = PlanPhaseName.BUILD, downWeek = true, volume = 1.0)

        for (colors in listOf(DarkExtended, LightExtended)) {
            assertEquals(colors.hairline, weekBarColor(down, colors))
            assertEquals(phaseColor(PlanPhaseName.BUILD, colors), weekBarColor(down.copy(downWeek = false), colors))
            assertEquals(
                plan.weeks.map { if (it.downWeek) colors.hairline else phaseColor(it.phase ?: PlanPhaseName.BASE, colors) },
                plan.weeks.map { weekBarColor(it, colors) },
            )
            assertTrue(PlanPhaseName.entries.none { phaseColor(it, colors) == colors.hairline })
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 101 only a flagged week is drawn and named as a down week, not one merely 20% lower`(method: String) {
        val plan = plan(method(method))
        val build = plan.weeks.indexOfFirst { it.phase == PlanPhaseName.BUILD }
        val lower = plan.weeks.mapIndexed { i, week -> if (i == build) week.copy(volume = 0.8 * plan.weeks[i - 1].volume) else week }
        val unflagged = plan.copy(weeks = lower)
        val flagged = plan.copy(weeks = lower.mapIndexed { i, week -> week.copy(downWeek = i == build) })

        for (colors in listOf(DarkExtended, LightExtended)) {
            assertEquals(phaseColor(PlanPhaseName.BUILD, colors), weekBarColor(unflagged.weeks[build], colors))
            assertEquals(colors.hairline, weekBarColor(flagged.weeks[build], colors))
        }
        assertFalse(showsDownWeeks(unflagged))
        assertTrue(showsDownWeeks(flagged))
    }
}
