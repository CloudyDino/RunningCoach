package com.runningcoach.domain

import java.time.LocalDate

/**
 * The resolved availability a plan is built around (SPEC AC 24): [days] holds every plan date that is not NORMAL, and
 * [earlierStretches] the days before the start date of the away stretches whose return window reaches it, or that run
 * on into the plan.
 */
data class PlanAvailability(
    val days: Map<LocalDate, DayAvailability> = emptyMap(),
    val earlierStretches: List<DateStretch> = emptyList(),
) {
    fun at(date: LocalDate): DayAvailability = days[date] ?: DayAvailability.NORMAL

    /**
     * The maximal runs of consecutive UNAVAILABLE [days] and [earlierStretches] days, by first day: adjacent periods are
     * merged (AC 30), so a stretch running on from before the start date into the plan is one stretch at its full length.
     */
    fun awayStretches(): List<DateStretch> =
        stretchesOf(
            days.filterValues { it.availability == Availability.UNAVAILABLE }.keys +
                earlierStretches.flatMap { it.first.datesUntil(it.last.plusDays(1)).toList() },
        )

    /** The maximal runs of consecutive LIMITED [days]: they add no return window (AC 38), but their weeks are held (AC 96). */
    fun limitedStretches(): List<DateStretch> = stretchesOf(days.filterValues { it.availability == Availability.LIMITED }.keys)

    /** The [limitedStretches] split where their cap changes, each with its cap in seconds (null: none), as a record stores them (SPEC AC 185). */
    fun limitedSpans(): List<Pair<DateStretch, Int?>> =
        days
            .filterValues { it.availability == Availability.LIMITED }
            .entries
            .groupBy({ it.value.capSec }, { it.key })
            .flatMap { (capSec, dates) -> stretchesOf(dates).map { it to capSec } }
            .sortedBy { it.first.first }

    companion object {
        val NONE = PlanAvailability()
    }
}
