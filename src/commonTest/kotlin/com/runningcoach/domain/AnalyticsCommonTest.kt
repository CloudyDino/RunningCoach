package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class AnalyticsCommonTest {
    @Test
    fun `analytics reads completed weeks consistently`() {
        val today = LocalDate(2028, 3, 6)
        val runs =
            listOf(
                RunActivity("a", LocalDateTime(2028, 2, 29, 7, 0), "Run", 5000.0, 1800, 1800, false, null),
                RunActivity("b", LocalDateTime(2028, 3, 6, 7, 0), "Run", 9000.0, 3600, 3600, false, null),
            )
        val weekly = Analytics.weeklyVolumes(runs, LocalDate(2028, 2, 28), today)
        assertEquals(listOf(5000.0, 9000.0), weekly.map { it.distanceM })
        assertEquals(5000.0, Analytics.longestRun(runs, today, 1, VolumeUnit.DISTANCE_M))
        assertEquals(1, Analytics.weeksWithRuns(runs, today, 1))
    }
}
