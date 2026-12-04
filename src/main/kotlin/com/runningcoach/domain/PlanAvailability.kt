package com.runningcoach.domain

import java.time.LocalDate

/**
 * The resolved availability a plan is built around (SPEC AC 24): [days] holds every plan date that is not NORMAL, and
 * [earlierStretches] the away stretches ending before the start date whose return window reaches it.
 */
data class PlanAvailability(
    val days: Map<LocalDate, DayAvailability> = emptyMap(),
    val earlierStretches: List<AwayStretch> = emptyList(),
) {
    fun at(date: LocalDate): DayAvailability = days[date] ?: DayAvailability.NORMAL

    /** The maximal runs of consecutive UNAVAILABLE [days], adjacent periods merged (AC 30), with [earlierStretches], by first day. */
    fun awayStretches(): List<AwayStretch> {
        val stretches = mutableListOf<AwayStretch>()
        for (date in days.filterValues { it.availability == Availability.UNAVAILABLE }.keys.sorted()) {
            val last = stretches.lastOrNull()
            if (last != null && last.last.plusDays(1) == date) {
                stretches[stretches.lastIndex] = last.copy(last = date)
            } else {
                stretches += AwayStretch(date, date, Availability.UNAVAILABLE)
            }
        }
        return (stretches + earlierStretches).sortedBy { it.first }
    }

    companion object {
        val NONE = PlanAvailability()
    }
}
