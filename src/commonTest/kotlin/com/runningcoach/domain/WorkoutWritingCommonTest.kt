package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WorkoutWritingCommonTest {
    private val pace = PaceBand(540.0, 570.0)
    private val long = LeafStep(StepLabels.LONG, 5550, 10 * METERS_PER_MILE, null, pace, StepIntensity.ACTIVE)

    @Test
    fun encodesAmountsAndRejectsAnUnpacedWorkout() {
        val distance = long.copy(durationSec = null, distanceM = 1609.344 * 2.25, distanceUnit = DistanceUnit.MI)
        assertEquals("- long 2.25mi 9:00/mi-9:30/mi Pace intensity=active", WorkoutEncoder.encodeLeaf(distance))
        assertFailsWith<IllegalArgumentException> { WorkoutEncoder.encodeLeaf(distance.copy(pace = null)) }
    }

    @Test
    fun editsOnlyTheChangedLineInTheOriginalUnits() {
        val description = "- Bring water\n- long 10mi 9:00/mi-9:30/mi Pace intensity=active"
        val trimmed = long.copy(durationSec = 4440, distanceM = 8 * METERS_PER_MILE)
        assertEquals(
            "- Bring water\n- long 8mi 9:00/mi-9:30/mi Pace intensity=active",
            WorkoutTextEditor.edit(description, listOf(long), listOf(trimmed)),
        )
        assertNull(WorkoutTextEditor.edit(description, emptyList(), listOf(trimmed)))
    }

    @Test
    fun changingRepeatCountPreservesTheRestOfTheHeader() {
        val description = "Repeat 12x  \n- long 10mi 9:00/mi-9:30/mi Pace intensity=active"
        val block = RepeatBlock(12, listOf(long))
        assertEquals(
            description.replace("12x", "4x"),
            WorkoutTextEditor.edit(description, listOf(block), listOf(block.copy(reps = 4))),
        )
    }

    @Test
    fun titlesRetainTheirDistanceUnit() {
        val easy = LeafStep(StepLabels.EASY, null, 2200.0, DistanceUnit.KM, pace, StepIntensity.ACTIVE)
        assertEquals("Easy 2.2 km", TitleDeriver.derive(WorkoutDoc(listOf(easy)), null, TitleStyle.DISTANCE, DistanceUnit.KM))
    }
}
