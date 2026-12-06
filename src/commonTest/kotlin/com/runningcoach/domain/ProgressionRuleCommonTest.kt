package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class ProgressionRuleCommonTest {
    @Test
    fun regainTiersAndBuildHoldsAreTheSameAcrossTargets() {
        assertEquals(
            listOf(30.0, 30.0, 45.0, 45.0, 67.5, 67.5, 90.0, 90.0, 90.0, 90.0, 95.0),
            ProgressionRule.levels(30.0, 90.0, runsPerWeek = 5, perSessionStep = 1.0, buildWeeks = 11),
        )
        assertEquals(
            listOf(30.0, 30.0, 30.0, 30.0, 35.0),
            ProgressionRule.levels(30.0, null, runsPerWeek = 5, perSessionStep = 1.0, buildWeeks = 5),
        )
    }

    @Test
    fun limitedDayCapsUseThePlanUnit() {
        assertEquals(30, ProgressionRule.capVolume(1800, VolumeUnit.TIME_SEC, 600.0, DistanceUnit.MI))
        assertEquals(30, ProgressionRule.capVolume(1800, VolumeUnit.DISTANCE_M, 600.0, DistanceUnit.MI))
    }
}
