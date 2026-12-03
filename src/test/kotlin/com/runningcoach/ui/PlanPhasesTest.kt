package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlannedWeek
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlanPhasesTest {
    private fun plan(method: com.runningcoach.domain.TrainingMethod) =
        PlanFixtures.plan(PlanFixtures.request(method, weeks = 16, raceDistanceM = HALF_MARATHON_M), ceilingFactor = 1.5)

    @Test
    fun `a Daniels plan runs base, build, one peak week, then tapers through race week`() {
        val plan = plan(DanielsMethod())
        val phases = planPhases(plan)

        assertEquals(plan.spec.weeks, phases.size)
        assertEquals(phases.sortedBy { it.ordinal }, phases, "phases never go backwards: $phases")
        assertEquals(1, phases.count { it == PlanPhase.PEAK })
        assertEquals(PlanPhase.TAPER, phases.last())
        val firstQuality = plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.minOf { it.weekIndex }
        assertTrue(phases.take(firstQuality).all { it == PlanPhase.BASE })
        assertTrue(phases[firstQuality] != PlanPhase.BASE)
    }

    @Test
    fun `the peak is the highest-volume week, race excluded, and every later week tapers`() {
        val plan = plan(SinglesMethod())
        val phases = planPhases(plan)
        val volumes = (0 until plan.spec.weeks).map(plan::weekVolumeExcludingRace)
        val peak = phases.indexOf(PlanPhase.PEAK)

        assertEquals(volumes.max(), volumes[peak])
        assertTrue(volumes.drop(peak + 1).all { it < volumes[peak] })
        assertTrue(phases.drop(peak + 1).all { it == PlanPhase.TAPER })
    }

    @Test
    fun `AC 116 a generated plan's bars take the generator's own phases, and only a plan without weeks the heuristic`() {
        val plan = plan(DanielsMethod())
        // Week for week the generator's phase, its lead-in (no phase) as Base.
        assertEquals(plan.weeks.map { it.phase?.name ?: PlanPhase.BASE.name }, phasesFor(plan).map { it.name })
        assertEquals(plan.spec.peakWeekIndex, phasesFor(plan).indexOf(PlanPhase.PEAK))
        // The fixture is one where the heuristic reads the weeks differently, so the generator's phases are the ones used.
        assertNotEquals(planPhases(plan), phasesFor(plan))
        assertEquals(planPhases(plan), phasesFor(plan.copy(weeks = emptyList())))
    }

    @Test
    fun `AC 82 a down week's bar takes the hairline role, and no other week's does`() {
        val plan = plan(DanielsMethod())

        assertEquals(
            BarRole.HAIRLINE,
            barRole(PlannedWeek(index = 4, fullWeek = 5, phase = PlanPhaseName.BUILD, downWeek = true, volume = 1.0)),
        )
        assertEquals(plan.weeks.map { BarRole.PHASE }, plan.weeks.map(::barRole))
    }
}
