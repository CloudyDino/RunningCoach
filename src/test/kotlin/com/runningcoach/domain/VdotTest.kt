package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VdotTest {
    // Reference zone paces (sec/mi) at VDOT 33 and 34, Daniels ch. 5; order E_FAST, E_SLOW, M, T, I, R.
    private val checkpoints =
        mapOf(
            33.0 to listOf(662.0, 736.0, 591.0, 573.0, 521.0, 488.0),
            34.0 to listOf(649.0, 720.0, 578.0, 560.0, 511.0, 478.0),
        )
    private val checkpointPoints = listOf(ZonePoint.E_FAST, ZonePoint.E_SLOW, ZonePoint.M, ZonePoint.T, ZonePoint.I, ZonePoint.R)
    private val fitTolerance = 1.4
    private val roundingAllowance = 0.5
    private val vdotRange = 30..85

    // Daniels race-equivalence table rows (Daniels ch. 5): distance m, listed race time s, the row's VDOT.
    private val raceTableRows =
        listOf(
            Triple(5000.0, 1840.0, 30.0),
            Triple(5000.0, 1448.0, 40.0),
            Triple(10000.0, 3003.0, 40.0),
            Triple(5000.0, 1197.0, 50.0),
            Triple(42195.0, 11449.0, 50.0),
            Triple(5000.0, 1023.0, 60.0),
        )
    private val tableVdotTolerance = 0.1
    private val tableTimeToleranceSec = 3.0

    @Test
    fun `vdot of a race-table time is the table row's vdot`() {
        for ((distance, time, rowVdot) in raceTableRows) {
            val derived = Vdot.vdot(distance, time)
            assertTrue(abs(derived - rowVdot) <= tableVdotTolerance, "$distance m in $time s: VDOT $derived vs table $rowVdot")
        }
    }

    @Test
    fun `predicted 5 km and 10 km race times match the race table`() {
        for ((distance, time, rowVdot) in raceTableRows.filter { it.first <= 10000.0 }) {
            val predicted = Vdot.raceTimeSec(rowVdot, distance)
            assertTrue(abs(predicted - time) <= tableTimeToleranceSec, "VDOT $rowVdot over $distance m: $predicted s vs table $time s")
        }
    }

    @Test
    fun `a slow marathon below the published vdot table is refused`() {
        val sixHourMarathon = Vdot.vdot(42195.0, 21600.0)

        assertTrue(sixHourMarathon < 30.0)
        assertEquals(null, Vdot.raceTimeSecOrNull(sixHourMarathon, 42195.0))
        assertEquals(null, Vdot.raceTimeSecOrNull(20.0, 42195.0))
    }

    @Test
    fun `race prediction rejects vdot outside Daniels table but includes its endpoints`() {
        assertTrue(Vdot.raceTimeSecOrNull(30.0, 5000.0) != null)
        assertTrue(Vdot.raceTimeSecOrNull(85.0, 5000.0) != null)
        assertEquals(null, Vdot.raceTimeSecOrNull(29.999, 5000.0))
        assertEquals(null, Vdot.raceTimeSecOrNull(85.001, 5000.0))
        assertEquals(null, Vdot.raceTimeSecOrNull(90.0, 42195.0))
        assertEquals(null, Vdot.raceTimeSecOrNull(10.0, 5000.0))
    }

    @Test
    fun `a race time outside the solver range is refused`() {
        assertThrows<IllegalArgumentException> { Vdot.raceTimeSec(85.0, 400.0) }
        assertThrows<IllegalArgumentException> { Vdot.raceTimeSec(0.05, 42195.0) }
    }

    @Test
    fun `zone paces reproduce the reference checkpoints within the fit tolerance (AC 47)`() {
        for ((vdot, reference) in checkpoints) {
            checkpointPoints.zip(reference).forEach { (point, ref) ->
                val derived = Vdot.paceSecPerMi(vdot, point)
                assertTrue(
                    abs(derived - ref) <= fitTolerance + roundingAllowance,
                    "VDOT $vdot $point derived $derived vs reference $ref",
                )
            }
        }
    }

    @Test
    fun `vdot of a predicted race time returns the starting vdot (AC 48)`() {
        for (vdot in listOf(30.0, 40.0, 50.0, 60.0)) {
            for (distance in listOf(5000.0, 10000.0, 21097.5, 42195.0)) {
                val roundTrip = Vdot.vdot(distance, Vdot.raceTimeSec(vdot, distance))
                assertTrue(abs(roundTrip - vdot) <= 0.01, "VDOT $vdot over $distance m round-trips to $roundTrip")
            }
        }
    }

    @Test
    fun `zone paces are ordered R, I, T, M, E fast, E slow for every vdot (AC 49)`() {
        val fastestFirst = listOf(ZonePoint.R, ZonePoint.I, ZonePoint.T, ZonePoint.M, ZonePoint.E_FAST, ZonePoint.E_SLOW)
        for (vdot in vdotRange) {
            val paces = fastestFirst.map { Vdot.paceSecPerMi(vdot.toDouble(), it) }
            assertTrue(paces.zipWithNext().all { (a, b) -> a < b }, "VDOT $vdot paces $paces")
        }
    }

    @Test
    fun `threshold pace is slower than 5 km race pace for every vdot (AC 50)`() {
        for (vdot in vdotRange) {
            val t = Vdot.paceSecPerMi(vdot.toDouble(), ZonePoint.T)
            val race5k = Vdot.racePaceSecPerMi(vdot.toDouble(), 5000.0)
            assertTrue(t > race5k, "VDOT $vdot T $t vs 5 km race pace $race5k")
        }
    }

    @Test
    fun `zones derive every band from the zone paces with fast end first`() {
        val vdot = 45.0
        val zones = Vdot.zones(vdot)
        val eSlow = Vdot.paceSecPerMi(vdot, ZonePoint.E_SLOW)
        val m = Vdot.paceSecPerMi(vdot, ZonePoint.M)
        val t = Vdot.paceSecPerMi(vdot, ZonePoint.T)
        val i = Vdot.paceSecPerMi(vdot, ZonePoint.I)
        val r = Vdot.paceSecPerMi(vdot, ZonePoint.R)
        assertEquals(PaceBand(Vdot.paceSecPerMi(vdot, ZonePoint.E_FAST), eSlow), zones.e)
        assertEquals(PaceBand(m - 5, m + 24), zones.m)
        assertEquals(PaceBand(t - 3, t + 3), zones.t)
        assertEquals(PaceBand(i - 5, i + 5), zones.i)
        assertEquals(PaceBand(r - 3, r + 3), zones.r)
        assertEquals(PaceBand(eSlow + 15, eSlow + 90), zones.rest)
        listOf(zones.e, zones.m, zones.t, zones.i, zones.r, zones.rest).forEach {
            assertTrue(it.fastSecPerMi < it.slowSecPerMi, "band $it")
        }
    }

    @Test
    fun `fromPace recovers the VDOT a zone pace came from`() {
        for (vdot in listOf(30.0, 46.1, 70.0)) {
            for (point in ZonePoint.entries) assertEquals(vdot, Vdot.fromPace(Vdot.paceSecPerMi(vdot, point), point), 1e-6)
        }
    }

    @Test
    fun `formatPace rounds half up to whole seconds`() {
        assertEquals("7:30", formatPace(449.5))
        assertEquals("7:29", formatPace(449.49))
        assertEquals("10:05", formatPace(605.0))
    }
}
