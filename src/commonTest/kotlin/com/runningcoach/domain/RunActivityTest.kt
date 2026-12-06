package com.runningcoach.domain

import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RunActivityTest {
    @Test
    fun localTimestampAndMovingPaceRemainPortable() {
        val run =
            RunActivity(
                id = "synthetic",
                startDateLocal = LocalDateTime.parse("2026-03-08T01:30:00.123"),
                type = "Run",
                distanceM = METERS_PER_MILE * 2,
                movingTimeSec = 1200,
                elapsedTimeSec = 1300,
                race = false,
                pairedEventId = null,
            )
        assertEquals("2026-03-08", run.startDateLocal.date.toString())
        assertEquals(0, LocalDateTime.parse("2026-03-08T01:30").second)
        assertEquals(600.0, run.paceSecPerMi)
        assertNull(run.copy(distanceM = 0.0).paceSecPerMi)
    }
}
