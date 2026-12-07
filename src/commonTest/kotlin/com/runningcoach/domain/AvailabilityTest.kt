package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AvailabilityTest {
    private val monday = LocalDate(2027, 3, 1)

    private fun span(
        availability: Availability,
        first: LocalDate = monday,
        last: LocalDate = monday.plus(6, DateTimeUnit.DAY),
        capSec: Int? = null,
        sports: List<String>? = null,
        kind: SpanKind = SpanKind.HOLIDAY,
    ) = CalendarSpan(1, kind, first, last, "Trip", null, availability, capSec, sports)

    @Test
    fun `a missing or unknown availability is UNAVAILABLE and the three names parse as themselves (AC 9)`() {
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.parse(null))
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.parse("MAYBE"))
        assertEquals(Availability.UNAVAILABLE, AvailabilityRules.parse("normal"))
        Availability.entries.forEach { assertEquals(it, AvailabilityRules.parse(it.name)) }
    }

    @Test
    fun `a date takes the most restrictive covering span and is NORMAL when none covers it (AC 11)`() {
        val normal = span(Availability.NORMAL)
        val limited = span(Availability.LIMITED, monday.plus(2, DateTimeUnit.DAY), monday.plus(4, DateTimeUnit.DAY))
        val away = span(Availability.UNAVAILABLE, monday.plus(4, DateTimeUnit.DAY), monday.plus(5, DateTimeUnit.DAY), kind = SpanKind.AWAY)
        val spans = listOf(normal, limited, away)

        assertEquals(DayAvailability.NORMAL, Availabilities.resolve(spans, monday))
        assertEquals(DayAvailability(Availability.LIMITED), Availabilities.resolve(spans, monday.plus(2, DateTimeUnit.DAY)))
        assertEquals(DayAvailability(Availability.UNAVAILABLE), Availabilities.resolve(spans, monday.plus(4, DateTimeUnit.DAY)))
        assertEquals(DayAvailability.NORMAL, Availabilities.resolve(spans, monday.plus(7, DateTimeUnit.DAY)))
        assertEquals(DayAvailability.NORMAL, Availabilities.resolve(emptyList(), monday))
    }

    @Test
    fun `a LIMITED span whose sports name no running is UNAVAILABLE, an empty, missing or running list stays LIMITED (AC 12)`() {
        fun on(sports: List<String>?) = Availabilities.resolve(listOf(span(Availability.LIMITED, sports = sports)), monday).availability

        assertEquals(Availability.UNAVAILABLE, on(listOf("Ride")))
        assertEquals(Availability.LIMITED, on(emptyList()))
        assertEquals(Availability.LIMITED, on(null))
        assertEquals(Availability.LIMITED, on(listOf("Run", "Ride")))
        assertEquals(Availability.LIMITED, on(listOf("TrailRun")))
        assertEquals(Availability.LIMITED, on(listOf("VirtualRun")))
        // Only LIMITED is narrowed by the sports list.
        assertEquals(Availability.NORMAL, AvailabilityRules.effective(Availability.NORMAL, listOf("Ride")))
    }

    @Test
    fun `a limited day's cap is the smallest among its LIMITED spans, none when none has one (AC 13)`() {
        val loose = span(Availability.LIMITED, capSec = 3600)
        val tight = span(Availability.LIMITED, monday.plus(1, DateTimeUnit.DAY), monday.plus(2, DateTimeUnit.DAY), capSec = 1800)
        val uncapped = span(Availability.LIMITED)

        assertEquals(
            DayAvailability(Availability.LIMITED, 1800),
            Availabilities.resolve(listOf(loose, tight, uncapped), monday.plus(1, DateTimeUnit.DAY)),
        )
        assertEquals(DayAvailability(Availability.LIMITED, 3600), Availabilities.resolve(listOf(loose, uncapped), monday))
        assertEquals(DayAvailability(Availability.LIMITED), Availabilities.resolve(listOf(uncapped), monday))
    }

    @Test
    fun `an UNAVAILABLE span over a capped LIMITED one gives UNAVAILABLE with no cap`() {
        val limited = span(Availability.LIMITED, capSec = 1800)
        // A LIMITED span with no running sport is unavailable, and its cap is not a limited day's cap.
        val rideOnly = span(Availability.LIMITED, capSec = 600, sports = listOf("Ride"))

        assertEquals(
            DayAvailability(Availability.UNAVAILABLE),
            Availabilities.resolve(listOf(limited, span(Availability.UNAVAILABLE)), monday),
        )
        assertEquals(DayAvailability(Availability.UNAVAILABLE), Availabilities.resolve(listOf(limited, rideOnly), monday))
    }

    @Test
    fun `a range holds only the dates that are not NORMAL`() {
        val spans =
            listOf(
                span(Availability.NORMAL),
                span(Availability.LIMITED, monday.plus(3, DateTimeUnit.DAY), monday.plus(4, DateTimeUnit.DAY), capSec = 2700),
            )

        assertEquals(
            mapOf(
                monday.plus(3, DateTimeUnit.DAY) to DayAvailability(Availability.LIMITED, 2700),
                monday.plus(4, DateTimeUnit.DAY) to DayAvailability(Availability.LIMITED, 2700),
            ),
            Availabilities.resolveRange(spans, monday, monday.plus(10, DateTimeUnit.DAY)),
        )
    }

    @Test
    fun `only an UNAVAILABLE SICK or INJURED span stops training, and any LIMITED or UNAVAILABLE span restricts (AC 15, 17)`() {
        for (kind in SpanKind.entries) {
            for (availability in Availability.entries) {
                val span = span(availability, kind = kind)

                assertEquals(kind.illness && availability == Availability.UNAVAILABLE, span.stopsTraining, "$kind $availability")
                assertEquals(availability != Availability.NORMAL, span.restricts, "$kind $availability")
            }
        }
        // A LIMITED illness with no running sport is unavailable.
        assertTrue(span(Availability.LIMITED, sports = listOf("Ride"), kind = SpanKind.SICK).stopsTraining)
    }

    @Test
    fun `an away period is named as yours in notes and an event span by its name`() {
        assertEquals("your away period", span(Availability.UNAVAILABLE, kind = SpanKind.AWAY).noteName)
        assertEquals("Trip", span(Availability.UNAVAILABLE).noteName)
    }
}
