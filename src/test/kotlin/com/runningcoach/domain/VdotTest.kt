package com.runningcoach.domain

import org.junit.jupiter.api.Test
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
    private val vdotRange = 20..85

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
        val t = Vdot.paceSecPerMi(vdot, ZonePoint.T)
        assertEquals(PaceBand(Vdot.paceSecPerMi(vdot, ZonePoint.E_FAST), eSlow), zones.e)
        assertEquals(PaceBand(t - 3, t + 3), zones.t)
        assertEquals(PaceBand(eSlow + 15, eSlow + 90), zones.rest)
        listOf(zones.e, zones.m, zones.t, zones.i, zones.r, zones.rest).forEach {
            assertTrue(it.fastSecPerMi < it.slowSecPerMi, "band $it")
        }
    }

    @Test
    fun `formatPace rounds half up to whole seconds`() {
        assertEquals("7:30", formatPace(449.5))
        assertEquals("7:29", formatPace(449.49))
        assertEquals("10:05", formatPace(605.0))
    }
}
