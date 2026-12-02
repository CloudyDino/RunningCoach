package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkoutEncoderTest {
    private val zones = Vdot.zones(40.0)

    private fun timed(
        label: String?,
        seconds: Int,
        pace: PaceBand = zones.e,
        intensity: StepIntensity = StepIntensity.ACTIVE,
    ) = LeafStep(label, seconds, null, null, pace, intensity)

    private fun distance(
        label: String?,
        meters: Double,
        unit: DistanceUnit,
        pace: PaceBand = zones.t,
        intensity: StepIntensity = StepIntensity.INTERVAL,
    ) = LeafStep(label, null, meters, unit, pace, intensity)

    private fun recovery(seconds: Int) = timed(StepLabels.WALK_BACK, seconds, zones.rest, StepIntensity.REST)

    private fun band(pace: PaceBand) = "${formatPace(pace.fastSecPerMi)}/mi-${formatPace(pace.slowSecPerMi)}/mi"

    private val session =
        listOf(
            timed(StepLabels.WARM_UP, 600, intensity = StepIntensity.WARMUP),
            RepeatBlock(4, listOf(timed(StepLabels.I, 210, zones.i, StepIntensity.INTERVAL), recovery(90))),
            RepeatBlock(3, listOf(distance(StepLabels.T, 1000.0, DistanceUnit.KM), recovery(60))),
            timed(StepLabels.COOL_DOWN, 600, intensity = StepIntensity.COOLDOWN),
        )

    @Test
    fun `durations are whole minutes or integer seconds, never fractional minutes (AC 139)`() {
        assertEquals("210s", WorkoutEncoder.amount(timed(StepLabels.EASY, 210)))
        assertEquals("25m", WorkoutEncoder.amount(timed(StepLabels.EASY, 25 * 60)))
        assertEquals("2m", WorkoutEncoder.amount(timed("walk", 120)))
        assertEquals("- easy 210s ${band(zones.e)} Pace intensity=active", WorkoutEncoder.encodeLeaf(timed(StepLabels.EASY, 210)))
        assertFalse(Regex("""\d+\.\d+m\b""").containsMatchIn(WorkoutEncoder.encode(session)))
    }

    @Test
    fun `every step line carries a fast-first pace target (AC 140)`() {
        val lines = WorkoutEncoder.encode(session).lines().filter { it.startsWith("- ") }
        val target = Regex("""(\d+):(\d{2})/mi-(\d+):(\d{2})/mi Pace""")

        assertEquals(6, lines.size)
        lines.forEach { line ->
            val match = assertNotNull(target.find(line), "no pace target in: $line")
            val (fm, fs, sm, ss) = match.destructured
            assertTrue(fm.toInt() * 60 + fs.toInt() < sm.toInt() * 60 + ss.toInt(), line)
        }
    }

    @Test
    fun `a band built slow end first is still written fast end first (AC 140)`() {
        val reversed = timed(StepLabels.EASY, 600, PaceBand(600.0, 540.0))

        assertEquals("- easy 10m 9:00/mi-10:00/mi Pace intensity=active", WorkoutEncoder.encodeLeaf(reversed))
    }

    @Test
    fun `an untargeted or amount-less step is refused rather than written`() {
        assertThrows<IllegalArgumentException> { WorkoutEncoder.encodeLeaf(timed(StepLabels.EASY, 600).copy(pace = null)) }
        assertThrows<IllegalArgumentException> { WorkoutEncoder.encodeLeaf(timed(StepLabels.EASY, 600).copy(durationSec = null)) }
    }

    @Test
    fun `a timed stride or hill sprint without a pace is written with no target (AC 9)`() {
        val strides = timed(StepLabels.STRIDES, 20).copy(pace = null)

        assertEquals("- strides 20s intensity=active", WorkoutEncoder.encodeLeaf(strides))
        assertEquals("- hill sprints 10s intensity=active", WorkoutEncoder.encodeLeaf(timed(StepLabels.HILL_SPRINTS, 10).copy(pace = null)))
        assertEquals(
            "- strides 20s ${band(zones.r)} Pace intensity=active",
            WorkoutEncoder.encodeLeaf(strides.copy(pace = zones.r)),
        )
    }

    @Test
    fun `a label precedes the amount (AC 142)`() {
        assertEquals("- walk back 60s ${band(zones.rest)} Pace intensity=rest", WorkoutEncoder.encodeLeaf(recovery(60)))
        assertEquals("- 60s ${band(zones.rest)} Pace intensity=rest", WorkoutEncoder.encodeLeaf(recovery(60).copy(label = null)))
    }

    @Test
    fun `metric distances are written in km, never bare m or k (AC 143)`() {
        assertEquals("5km", WorkoutEncoder.amount(distance(StepLabels.RACE, 5000.0, DistanceUnit.KM)))
        assertEquals("0.4km", WorkoutEncoder.amount(distance(StepLabels.R, 400.0, DistanceUnit.KM)))
        assertEquals("2.2mi", WorkoutEncoder.amount(distance(StepLabels.EASY, 2.2 * METERS_PER_MILE, DistanceUnit.MI)))
        assertEquals("21.1km", WorkoutEncoder.amount(distance(StepLabels.RACE, HALF_MARATHON_M, DistanceUnit.KM)))

        val text =
            WorkoutEncoder.encode(
                listOf(distance(StepLabels.RACE, 5000.0, DistanceUnit.KM), distance(StepLabels.R, 400.0, DistanceUnit.KM)),
            )
        assertFalse(Regex("""\b\d+m\b""").containsMatchIn(text), text)
        assertFalse(Regex("""\d+k\b""").containsMatchIn(text), text)
    }

    @Test
    fun `a distance step with a duration is written by its distance`() {
        val both = distance(StepLabels.T, METERS_PER_MILE, DistanceUnit.MI).copy(durationSec = 380)

        assertEquals("1mi", WorkoutEncoder.amount(both))
    }

    @Test
    fun `a step with both amounts and no unit is written by its duration, never as a distance (AC 19)`() {
        val ambiguous = distance(StepLabels.EASY, 2 * METERS_PER_MILE, DistanceUnit.MI).copy(distanceUnit = null, durationSec = 1140)

        assertEquals("19m", WorkoutEncoder.amount(ambiguous))
    }

    @Test
    fun `repeat blocks are an Nx line then their steps, blocks separated by blank lines (AC 144)`() {
        val expected =
            """
            - warm up 10m ${band(zones.e)} Pace intensity=warmup

            4x
            - I 210s ${band(zones.i)} Pace intensity=interval
            - walk back 90s ${band(zones.rest)} Pace intensity=rest

            3x
            - T 1km ${band(zones.t)} Pace intensity=interval
            - walk back 60s ${band(zones.rest)} Pace intensity=rest

            - cool down 10m ${band(zones.e)} Pace intensity=cooldown
            """.trimIndent()

        assertEquals(expected, WorkoutEncoder.encode(session))
    }
}
