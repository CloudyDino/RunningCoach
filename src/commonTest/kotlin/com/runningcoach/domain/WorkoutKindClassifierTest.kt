package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class WorkoutKindClassifierTest {
    private fun workout(
        name: String,
        label: String? = null,
    ) = PlanWorkout(
        1,
        2,
        0,
        name,
        null,
        label?.let { WorkoutDoc(listOf(LeafStep(it, 60, null, null, null, StepIntensity.ACTIVE))) },
    )

    @Test
    fun `race then titled long run take priority over quality`() {
        val quality = setOf(Zone.T)
        assertEquals(WorkoutKind.RACE, WorkoutKindClassifier.classify(workout("Long Run"), quality, true))
        assertEquals(WorkoutKind.RACE, WorkoutKindClassifier.classify(workout("Long Run", "RACE"), quality, false))
        assertEquals(WorkoutKind.LONG, WorkoutKindClassifier.classify(workout("  long run"), quality, false))
        assertEquals(WorkoutKind.QUALITY, WorkoutKindClassifier.classify(workout("Long steady"), quality, false))
    }

    @Test
    fun `time trial, long label and easy fallback are classified`() {
        assertEquals(WorkoutKind.QUALITY, WorkoutKindClassifier.classify(workout("Time Trial"), emptySet(), false))
        assertEquals(WorkoutKind.LONG, WorkoutKindClassifier.classify(workout("Easy", "Long"), emptySet(), false))
        assertEquals(WorkoutKind.EASY, WorkoutKindClassifier.classify(workout("Easy"), emptySet(), false))
    }
}
