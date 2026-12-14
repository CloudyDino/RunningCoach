package com.runningcoach.domain

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VdotCommonTest {
    @Test
    fun raceEquivalencesStayWithinReferenceTolerance() {
        val references =
            listOf(
                Triple(5000.0, 1448.0, 40.0),
                Triple(10000.0, 3003.0, 40.0),
                Triple(42195.0, 11449.0, 50.0),
            )
        for ((distance, time, vdot) in references) {
            assertTrue(abs(Vdot.vdot(distance, time) - vdot) <= 0.1)
            if (distance <= 10000.0) assertTrue(abs(Vdot.raceTimeSec(vdot, distance) - time) <= 3.0)
        }
        val slowMarathonVdot = Vdot.vdot(42195.0, 21600.0)
        assertEquals(21600.0, Vdot.raceTimeSec(slowMarathonVdot, 42195.0), 0.01)
    }

    @Test
    fun unreachableRaceTimesAreNotClamped() {
        assertNull(Vdot.raceTimeSecOrNull(85.0, 400.0))
        assertNull(Vdot.raceTimeSecOrNull(0.05, 42195.0))
    }

    @Test
    fun distanceBandsTakeTheNextLongerStandardDistance() {
        assertEquals(DistanceBand.UP_TO_5K, DistanceBand.of(5000.0))
        assertEquals(DistanceBand.TEN_K, DistanceBand.of(5000.1))
        assertEquals(DistanceBand.HALF_MARATHON, DistanceBand.of(42194.9))
        assertEquals(DistanceBand.MARATHON, DistanceBand.of(42195.0))
    }

    @Test
    fun paceBandsAndRaceBandsHoldOutsideDanielsTable() {
        // A slow runner (VDOT 25) and a very fast one (VDOT 87) are paced, not refused: only the solver's range bounds them.
        for (vdot in listOf(25.0, 87.0)) {
            assertNotNull(SinglesMethod().bands(vdot).subT10)
            assertTrue(DanielsMethod().raceBand(vdot, 42195.0).midSecPerMi > 0.0)
            assertTrue(SinglesMethod().raceBand(vdot, 5000.0).midSecPerMi > 0.0)
        }
    }
}
