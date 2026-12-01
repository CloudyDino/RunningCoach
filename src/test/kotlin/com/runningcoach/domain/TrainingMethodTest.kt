package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrainingMethodTest {
    @ParameterizedTest(name = "VDOT {0}")
    @ValueSource(doubles = [35.0, 45.0, 55.0])
    fun `Singles sub-T bands span 15 km, half-marathon and 30 km race pace to 2 percent slower (AC 74)`(vdot: Double) {
        val bands = SinglesMethod().bands(vdot)

        for ((band, distanceM) in listOf(bands.subT3 to 15000.0, bands.subT6 to 21097.5, bands.subT10 to 30000.0)) {
            val racePace = Vdot.racePaceSecPerMi(vdot, distanceM)
            assertEquals(racePace, band!!.fastSecPerMi, 1e-9, "fast end at $distanceM m")
            assertEquals(racePace * 1.02, band.slowSecPerMi, 1e-9, "slow end at $distanceM m")
        }
    }

    @Test
    fun `Singles easy and rest are Daniels' and it prescribes no M, T, I or R band`() {
        val bands = SinglesMethod().bands(45.0)
        val zones = Vdot.zones(45.0)

        assertEquals(zones.e, bands.e)
        assertEquals(zones.rest, bands.rest)
        listOf(bands.m, bands.t, bands.i, bands.r).forEach { assertNull(it) }
        assertEquals(setOf(bands.e, bands.subT3, bands.subT6, bands.subT10, bands.rest), bands.all())
    }

    @Test
    fun `Daniels bands are the VDOT zones`() {
        val zones = Vdot.zones(45.0)

        assertEquals(
            MethodBands(45.0, zones.e, zones.m, zones.t, zones.i, zones.r, null, null, null, zones.rest),
            DanielsMethod().bands(45.0),
        )
    }

    @Test
    fun `zoneOf names the zone of each method band and nothing else`() {
        val daniels = DanielsMethod().bands(45.0)
        val singles = SinglesMethod().bands(45.0)

        assertEquals(
            listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R, Zone.REST),
            listOf(daniels.e, daniels.m!!, daniels.t!!, daniels.i!!, daniels.r!!, daniels.rest).map(daniels::zoneOf),
        )
        assertEquals(
            listOf(Zone.SUB_T, Zone.SUB_T, Zone.SUB_T),
            listOf(singles.subT3!!, singles.subT6!!, singles.subT10!!).map(singles::zoneOf),
        )
        assertNull(daniels.zoneOf(PaceBand(1.0, 2.0)))
    }

    @Test
    fun `Daniels caps are the per-session T, I, R shares and one quality day`() {
        val daniels = DanielsMethod()

        assertEquals(mapOf(Zone.T to 0.10, Zone.I to 0.08, Zone.R to 0.05), daniels.sessionZoneCaps)
        assertEquals(Zone.T, daniels.thresholdZone)
        assertEquals(30 * 60, daniels.thresholdMaxSecPerSession)
        assertEquals(0.35, daniels.longRunMaxShare)
        assertEquals(2, daniels.longRunExceptionAllowance)
        assertEquals(VolumeUnit.DISTANCE_M, daniels.volumeUnit)
        (3..7).forEach { assertEquals(1, daniels.maxQualitySessionsPerWeek(it)) }
    }

    @Test
    fun `Singles caps threshold time on sub-T with no zone caps and two or three sessions`() {
        val singles = SinglesMethod()

        assertEquals(emptyMap(), singles.sessionZoneCaps)
        assertEquals(Zone.SUB_T, singles.thresholdZone)
        assertEquals(30 * 60, singles.thresholdMaxSecPerSession)
        assertEquals(VolumeUnit.TIME_SEC, singles.volumeUnit)
        assertEquals(listOf(2, 2, 2, 3, 3), (3..7).map(singles::maxQualitySessionsPerWeek))
    }

    @Test
    fun `a copied method changes only the copied cap`() {
        val stricter = DanielsMethod(longRunMaxShare = 0.30)

        assertEquals(0.30, stricter.longRunMaxShare)
        assertEquals(DanielsMethod().copy(longRunMaxShare = 0.30), stricter)
        assertEquals(DanielsMethod().sessionZoneCaps, stricter.sessionZoneCaps)
    }

    @Test
    fun `methodFor returns each method's defaults`() {
        assertEquals(DanielsMethod(), methodFor(MethodId.DANIELS))
        assertEquals(SinglesMethod(), methodFor(MethodId.SINGLES))
    }

    @Test
    fun `a step's volume is its own amount, else the other converted at its band midpoint`() {
        val band = PaceBand(480.0, 520.0)
        val timed = LeafStep("easy", 600, null, null, band, StepIntensity.ACTIVE)
        val measured = LeafStep("easy", null, METERS_PER_MILE, DistanceUnit.MI, band, StepIntensity.ACTIVE)
        val untargeted = timed.copy(pace = null)

        assertEquals(600.0, timed.volume(VolumeUnit.TIME_SEC))
        assertEquals(600.0 / 500.0 * METERS_PER_MILE, timed.volume(VolumeUnit.DISTANCE_M), 1e-9)
        assertEquals(METERS_PER_MILE, measured.volume(VolumeUnit.DISTANCE_M))
        assertEquals(500.0, measured.volume(VolumeUnit.TIME_SEC), 1e-9)
        assertEquals(0.0, untargeted.volume(VolumeUnit.DISTANCE_M))
    }
}
