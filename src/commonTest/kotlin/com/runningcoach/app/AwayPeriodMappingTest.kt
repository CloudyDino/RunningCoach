package com.runningcoach.app

import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.domain.Availability
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class AwayPeriodMappingTest {
    @Test
    fun `away span identity matches desktop name UUID and preserves restrictions`() {
        val period = AwayPeriodRecord("2026-03-04", "2026-03-06", "LIMITED", maxMinutes = 30, note = "Travel", id = "synthetic")
        val span = AwayPeriodMapping.awaySpans(listOf(period)).single()
        assertEquals(-6847362997700604601L, span.eventId)
        assertEquals(LocalDate(2026, 3, 4), span.first)
        assertEquals(LocalDate(2026, 3, 6), span.last)
        assertEquals(Availability.LIMITED, span.availability)
        assertEquals(1800, span.capSec)
        assertEquals("Travel", span.note)
        val unicode = period.copy(id = "Away caf\u00e9 \uD83C\uDFC3")
        assertEquals(-545016702004835556L, AwayPeriodMapping.awaySpans(listOf(unicode)).single().eventId)
    }
}
