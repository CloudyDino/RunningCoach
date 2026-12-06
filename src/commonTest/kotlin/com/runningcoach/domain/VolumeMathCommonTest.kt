package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class VolumeMathCommonTest {
    @Test
    fun exactMultiplesRespectConservativeAndInclusiveRounding() {
        assertEquals(27, VolumeMath.floorUnits(2.8, 0.1))
        assertEquals(28, VolumeMath.wholeUnits(2.8, 0.1))
        assertEquals(28, VolumeMath.ceilUnits(2.8, 0.1))
    }

    @Test
    fun valuesBeyondFloatingPointSlackRoundNormally() {
        assertEquals(28, VolumeMath.floorUnits(2.80001, 0.1))
        assertEquals(27, VolumeMath.wholeUnits(2.79999, 0.1))
        assertEquals(29, VolumeMath.ceilUnits(2.80001, 0.1))
    }
}
