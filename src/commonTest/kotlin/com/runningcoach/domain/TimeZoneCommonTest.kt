package com.runningcoach.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class TimeZoneCommonTest {
    @Test
    fun namedZoneUsesTheCorrectDayAndDaylightSavingTransition() {
        initializeTestTimeZones()
        val zone = TimeZone.of("America/New_York")
        val before = Instant.parse("2026-03-08T06:59:59Z").toLocalDateTime(zone)
        val after = Instant.parse("2026-03-08T07:00:00Z").toLocalDateTime(zone)
        assertEquals(LocalDateTime(2026, 3, 8, 1, 59, 59), before)
        assertEquals(LocalDateTime(2026, 3, 8, 3, 0), after)
        assertEquals(
            LocalDateTime(2026, 3, 7, 18, 30),
            Instant.parse("2026-03-07T23:30:00Z").toLocalDateTime(zone),
        )
    }
}

internal expect fun initializeTestTimeZones()
