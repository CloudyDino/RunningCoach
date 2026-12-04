package com.runningcoach.domain

import java.time.LocalDate

/**
 * The resolved availability a plan is built around (SPEC AC 24): [days] holds every plan date that is not NORMAL, and
 * [earlierStretches] the away stretches ending before the start date whose return window reaches it.
 */
data class PlanAvailability(
    val days: Map<LocalDate, DayAvailability> = emptyMap(),
    val earlierStretches: List<DateStretch> = emptyList(),
) {
    fun at(date: LocalDate): DayAvailability = days[date] ?: DayAvailability.NORMAL

    /** The maximal runs of consecutive UNAVAILABLE [days], adjacent periods merged (AC 30), with [earlierStretches], by first day. */
    fun awayStretches(): List<DateStretch> =
        (stretchesOf(days.filterValues { it.availability == Availability.UNAVAILABLE }.keys) + earlierStretches).sortedBy { it.first }

    /** The maximal runs of consecutive LIMITED [days]: they add no return window (AC 38), but their weeks are held (AC 96). */
    fun limitedStretches(): List<DateStretch> = stretchesOf(days.filterValues { it.availability == Availability.LIMITED }.keys)

    companion object {
        val NONE = PlanAvailability()
    }
}
