package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class ProgressionRuleCommonTest {
    @Test
    fun buildHoldsAreTheSameAcrossTargets() {
        assertEquals(
            listOf(30.0, 30.0, 30.0, 30.0, 35.0),
            ProgressionRule.levels(30.0, runsPerWeek = 5, perSessionStep = 1.0, buildWeeks = 5),
        )
    }

    @Test
    fun limitedDayCapsUseThePlanUnit() {
        assertEquals(30, ProgressionRule.capVolume(1800, VolumeUnit.TIME_SEC, 600.0, DistanceUnit.MI))
        assertEquals(30, ProgressionRule.capVolume(1800, VolumeUnit.DISTANCE_M, 600.0, DistanceUnit.MI))
    }
}
