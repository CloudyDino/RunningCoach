package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** Resolves intervals.icu training availability (SPEC D12) from plain spans; read-only, nothing here is ever written. */
object Availabilities {
    /**
     * [date]'s availability: the most restrictive effective availability of the [spans] covering it, NORMAL when none
     * does (AC 11). A LIMITED day's cap is the smallest cap of the LIMITED spans covering it, none when none has one (AC 13).
     */
    fun resolve(
        spans: List<CalendarSpan>,
        date: LocalDate,
    ): DayAvailability {
        val covering = spans.filter { it.covers(date) }
        val availability = covering.maxOfOrNull { it.effectiveAvailability } ?: return DayAvailability.NORMAL
        val caps = covering.filter { it.effectiveAvailability == Availability.LIMITED }.mapNotNull { it.capSec }
        return AvailabilityRules.day(availability, caps.minOrNull())
    }

    /** Each date from [from] through [to] whose [resolve]d availability is not NORMAL. */
    fun resolveRange(
        spans: List<CalendarSpan>,
        from: LocalDate,
        to: LocalDate,
    ): Map<LocalDate, DayAvailability> =
        generateSequence(from) { it.plus(1, DateTimeUnit.DAY) }
            .takeWhile { it <= to }
            .map { it to resolve(spans, it) }
            .filter { it.second.availability != Availability.NORMAL }
            .toMap()
}
