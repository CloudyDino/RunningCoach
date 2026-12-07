package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * The resolved availability a plan is built around (SPEC AC 24): [days] holds every plan date that is not NORMAL, and
 * [earlierStretches] the days before the start date of the away stretches whose return window reaches it, or that run
 * on into the plan. [earlierVPre] is the V_pre of an earlier stretch, by its first day, where its caller knows it from
 * before the plan (a realigned plan's, AC 135); any other stretch's comes from the plan's own weeks (AC 35).
 */
data class PlanAvailability(
    val days: Map<LocalDate, DayAvailability> = emptyMap(),
    val earlierStretches: List<DateStretch> = emptyList(),
    val earlierVPre: Map<LocalDate, Double> = emptyMap(),
) {
    fun at(date: LocalDate): DayAvailability = days[date] ?: DayAvailability.NORMAL

    /**
     * The maximal runs of consecutive UNAVAILABLE [days] and [earlierStretches] days, by first day: adjacent periods are
     * merged (AC 30), so a stretch running on from before the start date into the plan is one stretch at its full length.
     */
    fun awayStretches(): List<DateStretch> =
        stretchesOf(
            days.filterValues { it.availability == Availability.UNAVAILABLE }.keys.map { it.toKotlinLocalDate() } +
                earlierStretches.flatMap { it.dates },
        )

    /** The maximal runs of consecutive LIMITED [days]: they add no return window (AC 38), but their weeks are held (AC 96). */
    fun limitedStretches(): List<DateStretch> =
        stretchesOf(
            days
                .filterValues {
                    it.availability == Availability.LIMITED
                }.keys
                .map { it.toKotlinLocalDate() },
        )

    /** The [limitedStretches] split where their cap changes, each with its cap in seconds (null: none), as a record stores them (SPEC AC 185). */
    fun limitedSpans(): List<Pair<DateStretch, Int?>> =
        days
            .filterValues { it.availability == Availability.LIMITED }
            .entries
            .groupBy({ it.value.capSec }, { it.key })
            .flatMap { (capSec, dates) -> stretchesOf(dates.map { it.toKotlinLocalDate() }).map { it to capSec } }
            .sortedBy { it.first.first }

    companion object {
        val NONE = PlanAvailability()

        /**
         * The availability of a plan from [start] through [last], each date resolved from [spans] (SPEC AC 24), with the
         * days before [start], back to [from], of the away stretches of 3 days or more whose return window reaches it, or
         * that run on into the plan, each judged at its full length across the start date (AC 30). The [away] days before
         * [start] count as away too, as a realigned plan's layoff and recorded stretches do (AC 135).
         */
        fun around(
            spans: List<CalendarSpan>,
            from: LocalDate,
            start: LocalDate,
            last: LocalDate,
            away: Collection<LocalDate> = emptyList(),
        ): PlanAvailability {
            val planDays =
                Availabilities
                    .resolveRange(
                        spans,
                        start.toKotlinLocalDate(),
                        last.toKotlinLocalDate(),
                    ).mapKeys { it.key.toJavaLocalDate() }
            val before =
                Availabilities.resolveRange(spans, from.toKotlinLocalDate(), start.minusDays(1).toKotlinLocalDate()).mapKeys {
                    it.key.toJavaLocalDate()
                }
            val unavailable = (before + planDays).filterValues { it.availability == Availability.UNAVAILABLE }.keys
            val earlier =
                stretchesOf((unavailable + away.filter { it < start }).map { it.toKotlinLocalDate() })
                    .filter {
                        it.first < start.toKotlinLocalDate() &&
                            (
                                it.last >= start.toKotlinLocalDate() ||
                                    GradedReturn.window(it)?.let { w -> w.last >= start.toKotlinLocalDate() } == true
                            )
                    }.map { it.copy(last = minOf(it.last, start.minusDays(1).toKotlinLocalDate())) }
            return PlanAvailability(planDays, earlier)
        }
    }
}
