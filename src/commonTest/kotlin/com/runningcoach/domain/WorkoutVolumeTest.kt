package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class WorkoutVolumeTest {
    @Test
    fun convertsMissingAmountsAtTheBandMidpoint() {
        val timed = LeafStep("easy", 600, null, null, PaceBand(590.0, 610.0), StepIntensity.ACTIVE)
        assertEquals(METERS_PER_MILE, timed.volume(VolumeUnit.DISTANCE_M), 1e-8)
        val distanced = timed.copy(durationSec = null, distanceM = METERS_PER_MILE, distanceUnit = DistanceUnit.MI)
        assertEquals(600.0, distanced.volume(VolumeUnit.TIME_SEC), 1e-8)
        assertEquals(0.0, timed.copy(pace = null).volume(VolumeUnit.DISTANCE_M))
    }

    @Test
    fun walkingCountsForTimeAndOnlyLegacyOrExternalDistance() {
        val walk = LeafStep(" Walk Back ", 120, METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.REST)
        assertEquals(0.0, walk.volume(VolumeUnit.DISTANCE_M))
        assertEquals(METERS_PER_MILE, walk.volume(VolumeUnit.DISTANCE_M, walksCounted = true))
        assertEquals(120.0, walk.volume(VolumeUnit.TIME_SEC))
    }
}
