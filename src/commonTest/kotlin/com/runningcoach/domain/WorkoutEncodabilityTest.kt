package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkoutEncodabilityTest {
    @Test
    fun requiresAmountsAndPacesExceptForTimedStridesOrHills() {
        val stride = LeafStep("STRIDES", 20, null, null, null, StepIntensity.ACTIVE)
        val easy = LeafStep("easy", 300, null, null, PaceBand(600.0, 620.0), StepIntensity.ACTIVE)
        assertTrue(WorkoutEncodability.isFullyEncodable(WorkoutDoc(listOf(stride, easy))))
        assertTrue(WorkoutEncodability.isFullyEncodable(WorkoutDoc(listOf(stride.copy(label = "Hill Sprint")))))
        assertFalse(WorkoutEncodability.isFullyEncodable(null))
        assertFalse(WorkoutEncodability.isFullyEncodable(WorkoutDoc(emptyList())))
        assertFalse(WorkoutEncodability.isFullyEncodable(WorkoutDoc(listOf(easy.copy(pace = null)))))
        assertFalse(WorkoutEncodability.isFullyEncodable(WorkoutDoc(listOf(stride.copy(durationSec = null, distanceM = 100.0)))))
        assertFalse(WorkoutEncodability.isFullyEncodable(WorkoutDoc(listOf(easy.copy(durationSec = null, distanceM = 100.0)))))
    }
}
