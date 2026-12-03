package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrainingMethodTest {
    @Test
    fun `a week is held to the long-run share from three runs at 35 percent`() {
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            assertFalse(method.longRunShareBinds(2), "${method.id}")
            assertTrue(method.longRunShareBinds(3), "${method.id}")
        }
    }

    @Test
    fun `a long run passes the share within 35 percent, or tied with another run in a week of too few runs (MAINT-5)`() {
        val method = DanielsMethod()

        assertTrue(method.longRunPassesShare(3.5, listOf(3.5, 3.25, 3.25)), "exactly at 35%")
        assertFalse(method.longRunPassesShare(4.0, listOf(4.0, 4.0, 1.0)), "3 runs, tied but 44%")
        assertTrue(method.longRunPassesShare(2.0, listOf(2.0, 2.0)), "2 runs, tied")
        assertFalse(method.longRunPassesShare(3.0, listOf(3.0, 1.0)), "2 runs, 75% and longer than the other")
        assertTrue(method.longRunPassesShare(2.0, listOf(2.0, 2.0 - 1e-7)), "2 runs, tied within float error")
    }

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
            MethodBands(zones.e, zones.m, zones.t, zones.i, zones.r, null, null, null, zones.rest),
            DanielsMethod().bands(45.0),
        )
    }

    @Test
    fun `Daniels E, M, T, I and R bands for a fixed VDOT are unchanged (AC 142)`() {
        val bands = DanielsMethod().bands(GOLDEN_VDOT)

        assertBand(476.547912706077, 531.4266515682693, bands.e)
        assertBand(418.8042386130893, 447.8042386130893, bands.m)
        assertBand(407.51116611840547, 413.51116611840547, bands.t)
        assertBand(368.31701870659975, 378.31701870659975, bands.i)
        assertBand(346.2003558547194, 352.2003558547194, bands.r)
    }

    @Test
    fun `Singles sub-T bands for a fixed VDOT are unchanged (AC 142)`() {
        val bands = SinglesMethod().bands(GOLDEN_VDOT)

        assertBand(409.16020106037473, 417.34340508158226, bands.subT3)
        assertBand(418.87546184685596, 427.25297108379306, bands.subT6)
        assertBand(428.7096952998211, 437.2838892058175, bands.subT10)
    }

    private fun assertBand(
        fastSecPerMi: Double,
        slowSecPerMi: Double,
        band: PaceBand?,
    ) {
        assertEquals(fastSecPerMi, band!!.fastSecPerMi, GOLDEN_TOLERANCE)
        assertEquals(slowSecPerMi, band.slowSecPerMi, GOLDEN_TOLERANCE)
    }

    @Test
    fun `Daniels caps are the per-session T, I, R shares and one quality day`() {
        val daniels = DanielsMethod()

        assertEquals(mapOf(Zone.T to 0.10, Zone.I to 0.08, Zone.R to 0.05), daniels.sessionZoneCaps)
        assertEquals(Zone.T, daniels.thresholdZone)
        assertEquals(30 * 60, daniels.thresholdMaxSecPerSession)
        assertEquals(0.35, daniels.longRunMaxShare)
        assertEquals(2, daniels.longRunExceptionAllowance)
        assertEquals(1609.344, daniels.easyRunMinimum)
        assertEquals(2 * 1609.344, daniels.injuryLongRunCut)
        assertEquals(VolumeUnit.DISTANCE_M, daniels.volumeUnit)
        (3..7).forEach { assertEquals(1, daniels.maxQualitySessionsPerWeek(it)) }
    }

    @Test
    fun `Singles caps threshold time on sub-T with no zone caps and two or three sessions`() {
        val singles = SinglesMethod()

        assertEquals(emptyMap(), singles.sessionZoneCaps)
        assertEquals(Zone.SUB_T, singles.thresholdZone)
        assertEquals(30 * 60, singles.thresholdMaxSecPerSession)
        assertEquals(0.35, singles.longRunMaxShare)
        assertEquals(2, singles.longRunExceptionAllowance)
        assertEquals(1200.0, singles.easyRunMinimum)
        assertEquals(1200.0, singles.injuryLongRunCut)
        assertEquals(VolumeUnit.TIME_SEC, singles.volumeUnit)
        assertEquals(listOf(2, 2, 2, 3, 3), (3..7).map(singles::maxQualitySessionsPerWeek))
    }

    @ParameterizedTest(name = "VDOT {0}")
    @ValueSource(doubles = [35.0, 45.0, 55.0])
    fun `a race band is centred on the VDOT race pace for its distance`(vdot: Double) {
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            for (distanceM in listOf(5000.0, 21097.5, 42195.0)) {
                val band = method.raceBand(vdot, distanceM)

                assertEquals(Vdot.racePaceSecPerMi(vdot, distanceM), band.midSecPerMi, 1e-9, "${method.id} $distanceM m")
                assertTrue(band.fastSecPerMi < band.slowSecPerMi)
            }
        }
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

    @Test
    fun `each method reads a plan's VDOT from its own anchor band, Daniels T over I, Singles the easy band's fast edge`() {
        val t46 = Vdot.zones(46.1).t
        val i55 = Vdot.zones(55.0).i

        assertEquals(46.1, DanielsMethod().vdotFromPaces(mapOf(Zone.T to t46, Zone.I to i55))!!, 1e-6)
        assertEquals(55.0, DanielsMethod().vdotFromPaces(mapOf(Zone.I to i55))!!, 1e-6)
        assertNull(DanielsMethod().vdotFromPaces(mapOf(Zone.E to Vdot.zones(46.1).e)))
        assertEquals(50.0, SinglesMethod().vdotFromPaces(mapOf(Zone.E to Vdot.zones(50.0).e))!!, 1e-6)
        assertNull(SinglesMethod().vdotFromPaces(mapOf(Zone.SUB_T to SinglesMethod().bands(50.0).subT6!!)))
    }

    @Test
    fun `paces with sub-T work and no T imply Singles, any other paces Daniels`() {
        val subT = SinglesMethod().bands(50.0).subT6!!
        val t = Vdot.zones(50.0).t

        assertEquals(MethodId.SINGLES, methodImpliedBy(mapOf(Zone.SUB_T to subT)).id)
        assertEquals(MethodId.DANIELS, methodImpliedBy(mapOf(Zone.SUB_T to subT, Zone.T to t)).id)
        assertEquals(MethodId.DANIELS, methodImpliedBy(emptyMap()).id)
    }

    @Test
    fun `a method's bands by zone list each prescribed training band once, sub-T once per rep length`() {
        val daniels = DanielsMethod().bands(50.0)
        val singles = SinglesMethod().bands(50.0)

        assertEquals(
            listOf(Zone.E to daniels.e, Zone.M to daniels.m, Zone.T to daniels.t, Zone.I to daniels.i, Zone.R to daniels.r),
            daniels.byZone(),
        )
        assertEquals(
            listOf(Zone.E to singles.e, Zone.SUB_T to singles.subT3, Zone.SUB_T to singles.subT6, Zone.SUB_T to singles.subT10),
            singles.byZone(),
        )
    }

    private companion object {
        const val GOLDEN_VDOT = 50.0
        const val GOLDEN_TOLERANCE = 1e-9
    }
}
