package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkoutZonesTest {
    private fun step(
        label: String?,
        intensity: StepIntensity = StepIntensity.ACTIVE,
        pace: PaceBand? = null,
    ) = LeafStep(label, 60, null, null, pace, intensity)

    @Test
    fun `fixed zones take precedence over labels and the hardest zone wins`() {
        assertEquals(Zone.REST, WorkoutZones.leafZone(step("T stride", StepIntensity.REST)))
        assertEquals(Zone.STRIDE, WorkoutZones.leafZone(step("T stride")))
        assertEquals(Zone.E, WorkoutZones.leafZone(step("  Injury cut 8 Mar")))
        assertFalse(WorkoutZones.isLabelled(step("unknown")))
        assertTrue(WorkoutZones.isLabelled(step("Race effort")))
        assertEquals(Zone.I, WorkoutZones.mainZoneOf(setOf(Zone.E, Zone.T, Zone.I)))
    }

    @Test
    fun `labelled pace chooses the most frequent and keeps first on a tie`() {
        val first = PaceBand(400.0, 410.0)
        val second = PaceBand(420.0, 430.0)
        val doc = WorkoutDoc(listOf(step("T", pace = first), step("T", pace = second), step("stride", pace = second)))
        val workout = PlanWorkout(1, 1, 0, "Workout", null, doc)
        assertEquals(mapOf(Zone.T to first), WorkoutZones.labelledPaces(listOf(workout)))
    }
}
