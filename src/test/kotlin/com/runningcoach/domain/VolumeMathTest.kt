package com.runningcoach.domain

import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression (AUD-3): the taper's run cap and race week's run cap took `floorUnits(x + slack × unit)`, whose two slacks
 * cancelled into a bare floor, so an 11.0 mi long run, 110 tenths that divide back to 109.99999999999999, capped runs at
 * 10.9 mi. Both caps now take [VolumeMath.wholeUnits], as do [ProgressionRule.capVolume] and [GradedReturn.cap].
 */
class VolumeMathTest {
    private val tenth = ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)

    @Test
    fun `an 11 point 0 mi long run caps the taper's runs at 11 point 0 mi, not 10 point 9`() {
        val longRun = 110 * tenth

        // The float error the cancelled slack let through: a bare floor would give 109.
        assertTrue(floor(longRun / tenth) < 110.0)
        assertEquals(110, VolumeMath.wholeUnits(longRun, tenth))
    }

    @Test
    fun `whole units keep every exact multiple of the unit, floor units drop one and ceil units keep it`() {
        for (unit in VolumeUnit.entries) {
            val whole = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
            (1..1000).forEach { k ->
                assertEquals(k, VolumeMath.wholeUnits(k * whole, whole), "$unit $k whole")
                assertEquals(k - 1, VolumeMath.floorUnits(k * whole, whole), "$unit $k floor")
                assertEquals(k, VolumeMath.ceilUnits(k * whole, whole), "$unit $k ceil")
            }
        }
    }

    @Test
    fun `a limited day's cap of exactly 11 point 0 mi is 110 whole tenths`() {
        // 110 minutes at 10:00/mi is 11.0 mi.
        assertEquals(110, ProgressionRule.capVolume(110 * 60, VolumeUnit.DISTANCE_M, 600.0, DistanceUnit.MI))
        assertEquals(110, ProgressionRule.capVolume(110 * 60 + 59, VolumeUnit.TIME_SEC, 600.0, DistanceUnit.MI))
    }
}
