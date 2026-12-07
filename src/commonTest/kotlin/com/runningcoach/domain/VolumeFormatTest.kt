package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class VolumeFormatTest {
    @Test
    fun `volume uses the method and chosen distance unit`() {
        assertEquals("4.2 mi", formatVolume(DanielsMethod(), 4.2 * METERS_PER_MILE))
        assertEquals("6.8 km", formatVolume(DanielsMethod(), 6_800.0, DistanceUnit.KM))
        assertEquals("35 min", formatVolume(SinglesMethod(), 2_100.0))
    }
}
