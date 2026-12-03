package com.runningcoach.domain

import java.time.LocalDate

/** How far a day is open to training; the ordinal order is restrictiveness, so the most restrictive is the largest. */
enum class Availability { NORMAL, LIMITED, UNAVAILABLE }

/** A date's resolved availability; [capSec] is the day's training-time cap, set only when LIMITED with a cap. */
data class DayAvailability(
    val availability: Availability,
    val capSec: Int? = null,
) {
    companion object {
        val NORMAL = DayAvailability(Availability.NORMAL)
    }
}

/** One weekday of the athlete's standing intervals.icu availability; [capSec] and [canTrainSports] as on a span. */
data class WeekdayAvailability(
    val availability: Availability,
    val capSec: Int? = null,
    val canTrainSports: List<String>? = null,
)

/** Resolves intervals.icu training availability (SPEC D12) from plain spans; read-only, nothing here is ever written. */
object Availabilities {
    /** The sports that make a LIMITED day a running day (AC 12). */
    val RUN_SPORTS: Set<String> = RUN_TYPES

    /** [value] as intervals.icu spells it; a missing or unknown value is UNAVAILABLE (AC 9). */
    fun parse(value: String?): Availability = Availability.entries.firstOrNull { it.name == value } ?: Availability.UNAVAILABLE

    /** [availability], with a LIMITED day whose non-empty [canTrainSports] names no running sport counted as UNAVAILABLE (AC 12). */
    fun effective(
        availability: Availability,
        canTrainSports: List<String>?,
    ): Availability =
        if (availability == Availability.LIMITED && !canTrainSports.isNullOrEmpty() && canTrainSports.none { it in RUN_SPORTS }) {
            Availability.UNAVAILABLE
        } else {
            availability
        }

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
        val cap =
            if (availability == Availability.LIMITED) {
                covering.filter { it.effectiveAvailability == Availability.LIMITED }.mapNotNull { it.capSec }.minOrNull()
            } else {
                null
            }
        return DayAvailability(availability, cap)
    }

    /** Each date from [from] through [to] whose [resolve]d availability is not NORMAL. */
    fun resolveRange(
        spans: List<CalendarSpan>,
        from: LocalDate,
        to: LocalDate,
    ): Map<LocalDate, DayAvailability> =
        generateSequence(from) { it.plusDays(1) }
            .takeWhile { it <= to }
            .map { it to resolve(spans, it) }
            .filter { it.second.availability != Availability.NORMAL }
            .toMap()
}
