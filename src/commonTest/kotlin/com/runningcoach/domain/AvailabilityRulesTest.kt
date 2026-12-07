package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class AvailabilityRulesTest {
    @Test
    fun `unknown availability is unavailable and running sports preserve a limited day`() {
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.parse(null))
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.parse("normal"))
        Availability.entries.forEach { assertEquals(it, AvailabilityRules.parse(it.name)) }
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.effective(Availability.LIMITED, listOf("Ride")))
        assertEquals(Availability.LIMITED, AvailabilityRules.effective(Availability.LIMITED, listOf("TrailRun")))
        assertEquals(Availability.LIMITED, AvailabilityRules.effective(Availability.LIMITED, emptyList()))
        assertEquals(Availability.LIMITED, AvailabilityRules.effective(Availability.LIMITED, null))
        assertEquals(Availability.NORMAL, AvailabilityRules.effective(Availability.NORMAL, listOf("Ride")))
    }

    @Test
    fun `only limited days retain their cap`() {
        assertEquals(DayAvailability(Availability.LIMITED, 1200), AvailabilityRules.day(Availability.LIMITED, 1200))
        assertEquals(DayAvailability(Availability.UNAVAILABLE), AvailabilityRules.day(Availability.UNAVAILABLE, 1200))
        assertEquals(DayAvailability.NORMAL, AvailabilityRules.day(Availability.NORMAL, 1200))
    }
}
