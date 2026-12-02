package com.runningcoach.ui

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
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
}
