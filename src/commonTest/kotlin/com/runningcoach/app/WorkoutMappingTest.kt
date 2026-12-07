package com.runningcoach.app

import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RepeatBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WorkoutMappingTest {
    @Test
    fun `readback retains unitless and unread pace information`() {
        val dto =
            WorkoutDto(
                7,
                folderId = 2,
                workoutDoc =
                    WorkoutDocDto(
                        steps =
                            listOf(
                                StepDto(distance = 5000.0, duration = 1800.0, pace = PaceTargetDto(90.0, 100.0, "percent")),
                                StepDto(
                                    reps = 2,
                                    steps = listOf(StepDto(distance = 1000.0, pace = PaceTargetDto(300.0, 320.0, "secs/km"))),
                                ),
                            ),
                    ),
            )
        val workout = WorkoutMapping.workout(dto)
        val first = workout.doc!!.steps[0] as LeafStep
        assertNull(first.distanceUnit)
        assertNull(first.pace)
        assertEquals("percent", first.unreadPaceUnits)
        val repeated = (workout.doc!!.steps[1] as RepeatBlock).steps.single()
        assertEquals(DistanceUnit.KM, repeated.distanceUnit)
        assertEquals(300.0 * METERS_PER_MILE / 1000.0, repeated.pace!!.fastSecPerMi, 1e-9)
        assertEquals(0, workout.day)
        assertEquals("", workout.name)
    }

    @Test
    fun `unknown pace units and missing folder are not silently accepted`() {
        assertNull(WorkoutMapping.secondsPerMileFactor("percent"))
        assertNull(WorkoutMapping.secondsPerMileFactor("secs/0m"))
        assertFailsWith<IllegalArgumentException> { WorkoutMapping.workout(WorkoutDto(7)) }
    }
}
