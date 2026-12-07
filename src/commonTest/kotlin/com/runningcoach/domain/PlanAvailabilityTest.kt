package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanAvailabilityTest {
    @Test
    fun `around retains preceding away days whose return reaches the plan`() {
        val span = CalendarSpan(1, SpanKind.AWAY, LocalDate(2027, 3, 1), LocalDate(2027, 3, 7), "", null)
        val availability = PlanAvailability.around(listOf(span), LocalDate(2027, 2, 20), LocalDate(2027, 3, 8), LocalDate(2027, 3, 20))
        assertEquals(listOf(DateStretch(LocalDate(2027, 3, 1), LocalDate(2027, 3, 7))), availability.earlierStretches)
        assertEquals(availability.earlierStretches, availability.awayStretches())
        assertEquals(DayAvailability.NORMAL, availability.at(LocalDate(2027, 3, 8)))
    }

    @Test
    fun `limited stretches split at changes to the cap`() {
        val availability =
            PlanAvailability(
                mapOf(
                    LocalDate(2027, 3, 1) to DayAvailability(Availability.LIMITED, 1200),
                    LocalDate(2027, 3, 2) to DayAvailability(Availability.LIMITED, 1200),
                    LocalDate(2027, 3, 3) to DayAvailability(Availability.LIMITED),
                ),
            )
        assertEquals(
            listOf(
                DateStretch(LocalDate(2027, 3, 1), LocalDate(2027, 3, 2)) to 1200,
                DateStretch(LocalDate(2027, 3, 3), LocalDate(2027, 3, 3)) to null,
            ),
            availability.limitedSpans(),
        )
    }
}
