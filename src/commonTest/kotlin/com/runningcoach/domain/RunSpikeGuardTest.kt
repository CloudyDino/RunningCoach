package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunSpikeGuardTest {
    @Test
    fun rollingWindowIncludesDayThirtyAndExcludesOlderAndSameDayRuns() {
        val date = LocalDate(2028, 4, 30)
        val runs =
            listOf(
                RunVolume(date.minus(30, DateTimeUnit.DAY), 10_000.0),
                RunVolume(date.minus(31, DateTimeUnit.DAY), 20_000.0),
                RunVolume(date, 30_000.0),
            )

        assertEquals(13_000.0, RunSpikeGuard.limit(date, runs))
        assertFalse(RunSpikeGuard.passes(date, 13_001.0, runs))
        assertTrue(RunSpikeGuard.passes(date, 13_000.0, runs))
    }

    @Test
    fun noReferenceLeavesTheExistingPerRunRulesInCharge() {
        val date = LocalDate(2028, 4, 30)

        assertNull(RunSpikeGuard.limit(date, emptyList()))
        assertTrue(RunSpikeGuard.passes(date, 30_000.0, emptyList()))
    }

    @Test
    fun completedHistoryUsesDistanceOrMovingDurationByPlanUnit() {
        val today = LocalDate(2028, 4, 30)
        val activities =
            listOf(
                RunActivity("run", LocalDateTime(2028, 4, 1, 7, 0), "Run", 5000.0, 1800, 1900, false, null),
                RunActivity("today", LocalDateTime(2028, 4, 30, 7, 0), "Run", 10_000.0, 3600, 3600, false, null),
                RunActivity("bike", LocalDateTime(2028, 4, 2, 7, 0), "Ride", 20_000.0, 3600, 3600, false, null),
            )

        assertEquals(listOf(RunVolume(LocalDate(2028, 4, 1), 5000.0)), RunSpikeGuard.history(activities, today, VolumeUnit.DISTANCE_M))
        assertEquals(listOf(RunVolume(LocalDate(2028, 4, 1), 1800.0)), RunSpikeGuard.history(activities, today, VolumeUnit.TIME_SEC))
    }
}
