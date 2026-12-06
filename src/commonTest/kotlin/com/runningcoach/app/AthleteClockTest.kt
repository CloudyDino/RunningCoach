package com.runningcoach.app

import com.runningcoach.domain.initializeTestTimeZones
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class AthleteClockTest {
    @Test
    fun athleteDateUsesIanaZoneAndDaylightSaving() {
        initializeTestTimeZones()
        val instant = Instant.parse("2026-03-08T04:30:00Z")
        assertEquals(LocalDate(2026, 3, 7), athleteDateAt("America/New_York", instant))
        assertEquals(LocalDate(2026, 3, 8), athleteDateAt("Pacific/Auckland", instant))
        assertEquals(LocalDate(2026, 3, 8), athleteDateAt("America/New_York", Instant.parse("2026-03-08T07:30:00Z")))
    }

    @Test
    fun missingOrInvalidZonesUseFallbackOnlyWhereRequested() {
        initializeTestTimeZones()
        val instant = Instant.parse("2026-03-08T04:30:00Z")
        val fallback = TimeZone.of("America/New_York")
        for (timezone in listOf(null, "", "Not/AZone")) {
            assertNull(athleteDateAt(timezone, instant))
            assertEquals(LocalDate(2026, 3, 7), athleteDateAtOrFallback(timezone, instant, fallback))
        }
    }
}
