package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TimeFormatTest {
    @Test
    fun durationsAndGoalTimesKeepTheirDesktopForms() {
        assertEquals("59:59", formatDuration(3599))
        assertEquals("1:00:00", formatDuration(3600))
        assertEquals("1:05:30", stepDurationText(3930))
        assertEquals("20 s", stepDurationText(20))
        assertEquals(3750, parseRaceTime(" 1:02:30 "))
        assertEquals(MAX_GOAL_TIME_SEC, parseGoalTime("24:00:00"))
        assertNull(parseGoalTime("24:00:01"))
        assertNull(parseRaceTime("1:60:00"))
        assertNull(parseRaceTime("600000:00:00"))
    }

    @Test
    fun paceTargetsUsePlanUnitsAndFastFirst() {
        val band = PaceBand(630.0, 600.0)
        assertEquals("10:00/mi-10:30/mi", band.wireText(DistanceUnit.MI))
        assertEquals("6:13/km-6:31/km", band.wireText(DistanceUnit.KM))
    }
}
