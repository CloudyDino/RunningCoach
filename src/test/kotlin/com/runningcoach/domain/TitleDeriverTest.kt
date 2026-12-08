package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitleDeriverTest {
    @Test
    fun `easy plus strides title shows the non-repeat distance, not the doc total (AC 145)`() {
        val doc = WorkoutDoc(listOf(easyMiles(2.2), strides(4)))

        assertEquals("Easy 2.2 mi + 4 Strides", TitleDeriver.derive(doc, null, TitleStyle.DISTANCE))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("idempotentCases")
    fun `deriving again from its own title returns the same title (AC 146)`(
        expected: String,
        doc: WorkoutDoc,
        style: TitleStyle,
    ) {
        val first = TitleDeriver.derive(doc, null, style)

        assertEquals(expected, first)
        assertEquals(first, TitleDeriver.derive(doc, first, style))
    }

    @Test
    fun `a given name keeps its base and gets its volume re-derived`() {
        assertEquals("Recovery 3.0 mi", TitleDeriver.derive(WorkoutDoc(listOf(easyMiles(3.0))), "Recovery 4.5 mi", TitleStyle.DISTANCE))
        assertEquals("Shakeout 20 min", TitleDeriver.derive(WorkoutDoc(listOf(easyMinutes(20))), "Shakeout 30 min", TitleStyle.MINUTES))
    }

    @Test
    fun `round metric reps read in metres below 1 km, in kilometres from 1 km, and other reps in miles`() {
        fun reps(metres: Double) = WorkoutDoc(listOf(RepeatBlock(2, listOf(work(StepLabels.T, metres, 300), walkBack()))))
        val metric = WorkoutDoc(listOf(RepeatBlock(8, listOf(work(StepLabels.R, 401.5, 75), walkBack()))))
        val mile = WorkoutDoc(listOf(RepeatBlock(3, listOf(work(StepLabels.T, METERS_PER_MILE, 400), walkBack()))))

        assertEquals("8 x 400 m @ Repetition", TitleDeriver.derive(metric, null, TitleStyle.DISTANCE))
        assertEquals("2 x 1 km @ Threshold", TitleDeriver.derive(reps(1000.0), null, TitleStyle.DISTANCE))
        assertEquals("2 x 1.2 km @ Threshold", TitleDeriver.derive(reps(1200.0), null, TitleStyle.DISTANCE))
        assertEquals("3 x 1 mi @ Threshold", TitleDeriver.derive(mile, null, TitleStyle.DISTANCE))
    }

    @Test
    fun `a title written before kilometre reps still matches its steps, and no other does`() {
        val doc = WorkoutDoc(listOf(RepeatBlock(5, listOf(work(StepLabels.I, 1000.0, 240), walkBack()))))
        val metric = WorkoutDoc(listOf(RepeatBlock(8, listOf(work(StepLabels.R, 450.0, 90), walkBack()))))

        assertTrue(TitleDeriver.matches("5 x 1 km @ Interval", doc, TitleStyle.DISTANCE))
        assertTrue(TitleDeriver.matches("5 x 1000 m @ Interval", doc, TitleStyle.DISTANCE))
        assertFalse(TitleDeriver.matches("5 x 800 m @ Interval", doc, TitleStyle.DISTANCE))
        assertFalse(TitleDeriver.matches("5 x 1000 m @ Interval", doc, TitleStyle.MINUTES))
        assertEquals("8 x 450 m @ Repetition", TitleDeriver.derive(metric, null, TitleStyle.DISTANCE, DistanceUnit.KM))
        assertTrue(TitleDeriver.matches("8 x 0.45 km @ Repetition", metric, TitleStyle.DISTANCE, DistanceUnit.KM))
    }

    @Test
    fun `an embedded threshold rep titles the easy distance around it`() {
        val doc = WorkoutDoc(listOf(easyMiles(2.0), work(StepLabels.T, 1500.0, 600), easyMiles(1.0)))

        assertEquals("Easy 3.0 mi + 10 min Threshold", TitleDeriver.derive(doc, null, TitleStyle.DISTANCE))
    }

    @Test
    fun `a rep of whole minutes reads in minutes, a part minute as m_ss min, and from an hour as h_mm_ss alone`() {
        fun title(seconds: Int) =
            TitleDeriver.derive(
                WorkoutDoc(listOf(RepeatBlock(2, listOf(work(StepLabels.T, 5000.0, seconds), walkBack())))),
                null,
                TitleStyle.MINUTES,
            )

        assertEquals("2 x 65 min @ Threshold", title(3900))
        assertEquals("2 x 4:30 min @ Threshold", title(270))
        assertEquals("2 x 1:05:30 @ Threshold", title(3930))
    }

    companion object {
        private const val STRIDE_M = 110.0
        private const val WALK_BACK_M = 60.0
        private val zones = Vdot.zones(40.0)

        private fun easyMiles(miles: Double) =
            LeafStep(StepLabels.EASY, null, miles * METERS_PER_MILE, DistanceUnit.MI, zones.e, StepIntensity.ACTIVE)

        // Read back from intervals.icu, a timed step also carries the distance its pace target implies.
        private fun easyMinutes(minutes: Int) =
            LeafStep(StepLabels.EASY, minutes * 60, minutes * 160.0, null, zones.e, StepIntensity.ACTIVE)

        private fun work(
            label: String,
            meters: Double,
            seconds: Int,
        ) = LeafStep(label, seconds, meters, null, zones.t, StepIntensity.INTERVAL)

        private fun walkBack() = LeafStep(StepLabels.WALK_BACK, 60, WALK_BACK_M, null, zones.rest, StepIntensity.REST)

        private fun strides(reps: Int) =
            RepeatBlock(reps, listOf(LeafStep(StepLabels.STRIDES, 20, STRIDE_M, null, zones.r, StepIntensity.ACTIVE), walkBack()))

        @JvmStatic
        fun idempotentCases(): List<Arguments> {
            val warmUp = LeafStep(StepLabels.WARM_UP, 600, 1500.0, null, zones.e, StepIntensity.WARMUP)
            val coolDown = warmUp.copy(label = StepLabels.COOL_DOWN, intensity = StepIntensity.COOLDOWN)
            val long = easyMiles(8.0).copy(label = StepLabels.LONG)
            val race = LeafStep(StepLabels.RACE, null, 10000.0, DistanceUnit.KM, zones.t, StepIntensity.INTERVAL)
            return listOf(
                Arguments.of("Easy 5.0 mi", WorkoutDoc(listOf(easyMiles(5.0))), TitleStyle.DISTANCE),
                Arguments.of("Long Run 8.0 mi", WorkoutDoc(listOf(long)), TitleStyle.DISTANCE),
                Arguments.of("Easy 3.0 mi + 6 Strides", WorkoutDoc(listOf(easyMiles(3.0), strides(6))), TitleStyle.DISTANCE),
                Arguments.of(
                    "5 x 1 km @ Interval",
                    WorkoutDoc(listOf(warmUp, RepeatBlock(5, listOf(work(StepLabels.I, 1000.0, 240), walkBack())), coolDown)),
                    TitleStyle.DISTANCE,
                ),
                Arguments.of("Race", WorkoutDoc(listOf(warmUp, race, coolDown)), TitleStyle.DISTANCE),
                Arguments.of("Easy 25 min", WorkoutDoc(listOf(easyMinutes(25))), TitleStyle.MINUTES),
                Arguments.of("Long Run 90 min", WorkoutDoc(listOf(easyMinutes(90).copy(label = StepLabels.LONG))), TitleStyle.MINUTES),
                Arguments.of(
                    "10 x 3 min @ Sub-T",
                    WorkoutDoc(listOf(warmUp, RepeatBlock(10, listOf(work(StepLabels.SUB_T, 620.0, 180), walkBack())), coolDown)),
                    TitleStyle.MINUTES,
                ),
                Arguments.of("Race", WorkoutDoc(listOf(warmUp, race, coolDown)), TitleStyle.MINUTES),
            )
        }
    }
}
