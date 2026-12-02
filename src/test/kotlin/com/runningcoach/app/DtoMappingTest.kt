package com.runningcoach.app

import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.leaves
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DtoMappingTest {
    private val zones = Vdot.zones(40.0)

    private val written: List<StepNode> =
        listOf(
            LeafStep(StepLabels.WARM_UP, null, 2 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.WARMUP),
            RepeatBlock(
                4,
                listOf(
                    LeafStep(StepLabels.T, null, 1000.0, DistanceUnit.KM, zones.t, StepIntensity.INTERVAL),
                    LeafStep(StepLabels.WALK_BACK, 90, null, null, zones.rest, StepIntensity.REST),
                ),
            ),
            LeafStep(StepLabels.EASY, 600, null, null, zones.e, StepIntensity.ACTIVE),
            LeafStep(StepLabels.COOL_DOWN, null, 1.5 * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.COOLDOWN),
        )

    // As intervals.icu parses a written step: the amount it was written with, a pace target, and no unit field.
    private fun dto(leaf: LeafStep) =
        StepDto(
            text = leaf.label,
            distance = leaf.distanceM,
            duration = leaf.durationSec?.toDouble(),
            intensity = leaf.intensity.wire,
            pace = leaf.pace?.let { PaceTargetDto(it.fastSecPerMi, it.slowSecPerMi, "secs/mi") },
        )

    private fun dto(node: StepNode): StepDto =
        when (node) {
            is LeafStep -> dto(node)
            is RepeatBlock -> StepDto(reps = node.reps, steps = node.steps.map(::dto))
        }

    @Test
    fun `read-back distance steps stay distances within 1 m and time steps durations within 1 s (AC 7, 19)`() {
        val mapped = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = written.map(::dto))))

        assertEquals(WorkoutEncoder.encode(written), WorkoutEncoder.encode(mapped.steps))
        val pairs = WorkoutDoc(written).leaves().zip(mapped.leaves())
        pairs.forEach { (original, read) ->
            assertEquals(original.distanceUnit, read.distanceUnit, "$read")
            val distance = original.distanceM
            if (distance != null) {
                assertTrue(abs(distance - checkNotNull(read.distanceM)) <= 1.0, "$read")
                assertNull(read.durationSec, "$read")
            } else {
                assertTrue(abs(checkNotNull(original.durationSec) - checkNotNull(read.durationSec)) <= 1, "$read")
                assertNull(read.distanceM, "$read")
            }
        }
    }

    @Test
    fun `a read-back step with both a distance and a duration keeps both amounts and no unit, so it never becomes a distance (AC 19)`() {
        val both = StepDto(StepLabels.EASY, distance = 2 * METERS_PER_MILE, duration = 1140.0, intensity = "active")

        val leaf = assertNotNull(DtoMapping.doc(WorkoutDocDto(steps = listOf(both)))).steps.single() as LeafStep

        assertNull(leaf.distanceUnit)
        assertEquals(2 * METERS_PER_MILE, leaf.distanceM)
        assertEquals(1140, leaf.durationSec)
        assertEquals("19m", WorkoutEncoder.amount(leaf))
    }
}
