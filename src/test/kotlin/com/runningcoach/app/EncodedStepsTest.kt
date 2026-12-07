package com.runningcoach.app

import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.leaves
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** RR-2: a workout of steps alone is written over in place only when its encoded text reads back as the very same steps. */
class EncodedStepsTest {
    private val easy = PaceBand(540.0, 600.0)

    /** [text]'s steps as intervals.icu reports them, a paced step with both its amounts, as the app maps them. */
    private fun read(text: String): WorkoutDoc = assertNotNull(DtoMapping.doc(IcuText.docDto(text, bothAmounts = true)))

    private fun reproduced(doc: WorkoutDoc) = EncodedSteps.reproduces(doc, WorkoutEncoder.encode(doc.steps))

    @Test
    fun `a session of steps alone with repeats, strides and walks reads back from its encoded text step for step`() {
        val doc = read(SESSION)

        assertTrue(reproduced(doc), WorkoutEncoder.encode(doc.steps))
        // Every paced step carries the distance intervals.icu derives for it, which the read reproduces too.
        assertTrue(doc.leaves().filter { it.pace != null }.all { it.distanceM != null && it.durationSec != null }, "${doc.leaves()}")
        assertEquals(doc, DtoMapping.doc(EncodedSteps.parse(WorkoutEncoder.encode(doc.steps))))
    }

    @Test
    fun `a km distance to three decimals does not read back exactly, stated alone or with its derived time`() {
        // Stated in km, it is written to two decimals (5.01km); read back with its time, it is written as a rounded time.
        val stated = WorkoutDoc(listOf(LeafStep("easy", null, 5005.0, DistanceUnit.KM, easy, StepIntensity.ACTIVE)))
        assertEquals("- easy 5.01km 9:00/mi-10:00/mi Pace intensity=active", WorkoutEncoder.encode(stated.steps))

        assertFalse(reproduced(stated))
        assertFalse(reproduced(read("- easy 5.005km 9:00/mi-10:00/mi Pace intensity=active")))
    }

    @Test
    fun `a pace with a fraction of a second does not read back exactly, alone or in a repeat`() {
        val timed = read("- easy 30m 9:00/mi-10:00/mi Pace intensity=active").leaves().single()
        val fractional = timed.copy(pace = PaceBand(540.4, 600.0))

        assertFalse(reproduced(WorkoutDoc(listOf(fractional))))
        val walk = read("- walk 90s 18:00/mi-24:00/mi Pace intensity=rest").leaves().single()
        assertFalse(reproduced(WorkoutDoc(listOf(RepeatBlock(4, listOf(timed, walk.copy(pace = PaceBand(1080.0, 1440.6))))))))
    }

    @Test
    fun `a per-km pace, written back per mile, does not read back exactly`() {
        assertFalse(reproduced(read("- easy 30m 5:35/km-6:13/km Pace intensity=active")))
    }

    @Test
    fun `a stride's time, a walk's label or a repeat count changed on the way back is not the same session`() {
        val doc = read(SESSION)
        val text = WorkoutEncoder.encode(doc.steps)

        assertFalse(EncodedSteps.reproduces(doc, text.replace("- strides 20s", "- strides 21s")))
        assertFalse(EncodedSteps.reproduces(doc, text.replace("- walk back 60s", "- walk-back 60s")))
        assertFalse(EncodedSteps.reproduces(doc, text.replace("6x", "5x")))
        assertFalse(EncodedSteps.reproduces(doc, text.replace("intensity=rest", "intensity=active")))
    }

    @ParameterizedTest
    @MethodSource("methodsAndUnits")
    fun `every workout of a generated plan, read back as written, may be edited in place`(
        method: TrainingMethod,
        unit: DistanceUnit,
    ) {
        val request = PlanFixtures.requestAtMiles(method, miles = 30, weeks = 12, runsPerWeek = 5, raceDistanceM = TEN_K_M)
        val plan = PlanFixtures.planAt(request.copy(distanceUnit = unit), assertNotNull(request.volumeCeiling))
        val read = IcuText.readBack(plan).map { it.copy(doc = DtoMapping.doc(IcuText.docDto(it.description!!, bothAmounts = true))) }

        assertTrue(read.isNotEmpty())
        assertEquals(emptyList(), read.filterNot { AcceptService.restorable(it) }.map { it.name })
    }

    companion object {
        private const val TEN_K_M = 10000.0

        // A session of steps alone as the app writes one: a paced warm-up, repeats with walks, strides with walk backs.
        val SESSION =
            """
            - warm up 10m 9:00/mi-10:00/mi Pace intensity=warmup

            4x
            - I 3m 6:30/mi-6:45/mi Pace intensity=interval
            - walk 90s 18:00/mi-24:00/mi Pace intensity=rest

            6x
            - strides 20s intensity=active
            - walk back 60s 18:00/mi-24:00/mi Pace intensity=rest

            - cool down 10m 9:00/mi-10:00/mi Pace intensity=cooldown
            """.trimIndent()

        @JvmStatic
        fun methodsAndUnits(): List<Arguments> =
            PlanFixtures.methods().flatMap { method -> DistanceUnit.entries.map { Arguments.of(method, it) } }
    }
}
